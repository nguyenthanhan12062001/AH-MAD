package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.AgentMode
import com.androidharness.appp.agent.PermissionMode

/**
 * AH-MADS Phase 2 – Project Manager orchestration.
 *
 * PM is the only agent allowed to answer the user. This class plans and tracks
 * real work; it does not call an LLM by itself and never invents progress.
 */
class MadsProjectManager(
    private val orchestrator: MadsAgentOrchestrator = MadsAgentOrchestrator(),
) {
    val activityManager: MadsAgentActivityManager get() = orchestrator.activityManager
    val budgetManager: MadsAgentBudgetManager get() = orchestrator.budgetManager

    /** Only PM may produce the final user-facing answer. */
    fun requirePmUserFacing() {
        orchestrator.requireUserFacing(MadsAgentId.PROJECT_MANAGER)
    }

    fun capabilities(): List<MadsPmCapability> =
        orchestrator.directory().map { entry ->
            MadsPmCapability(
                agent = entry.id,
                displayName = entry.displayName,
                role = entry.role,
                canDo = entry.responsibilities,
                permissions = entry.permissions,
                limits = limitsFor(entry.id),
                currentStatus = entry.status,
                currentTaskId = entry.currentTaskId,
                currentTaskTitle = entry.currentTaskTitle,
            )
        }

    /** PM checks remaining shared budget before assigning work. */
    fun budgetSnapshot(): MadsBudgetSnapshot = orchestrator.budgetManager.snapshot()

    fun setTokenBudget(settings: MadsTokenBudgetSettings) { orchestrator.budgetManager.setTokenBudget(settings) }

    fun analyzeRequest(request: MadsPmRequest): MadsRequestAnalysis {
        val route = orchestrator.route(
            requestText = request.text,
            touchesMultipleModules = request.touchesMultipleModules,
            needsArchitectureChange = request.needsArchitectureChange,
        )
        val complexity = when (route.kind) {
            MadsRequestKind.SIMPLE_QUESTION,
            MadsRequestKind.EXPLAIN_CODE,
            MadsRequestKind.SMALL_FIX,
            MadsRequestKind.SMALL_EDIT,
            -> MadsComplexity.SIMPLE
            MadsRequestKind.UNKNOWN -> MadsComplexity.UNKNOWN
            else -> MadsComplexity.COMPLEX
        }
        val requiredAgents = requiredAgentsFor(route, request)
        val reviewer = reviewerPolicyFor(route, request)
        return MadsRequestAnalysis(
            intent = request.text.trim().take(500),
            kind = route.kind,
            workflow = route.workflow,
            complexity = complexity,
            requiredAgents = requiredAgents,
            needsReviewer = reviewer.required,
            reviewerPolicy = reviewer,
            reason = route.reason,
            capabilityChecks = requiredAgents.map { agent ->
                val capability = capabilities().first { it.agent == agent }
                MadsCapabilityCheck(agent, ok = true, note = capability.limits.joinToString("; ") { it.name })
            },
        )
    }

    /** PM splits orchestration work into small, ordered tasks; no agent is called mechanically. */
    fun plan(request: MadsPmRequest): MadsPmPlan {
        val analysis = analyzeRequest(request)
        val taskId = request.id.ifBlank { "mads-task" }
        val permissionMode = request.permissionMode
        val tasks = if (analysis.workflow == MadsWorkflow.LIGHTWEIGHT) {
            emptyList()
        } else tasksFor(analysis, taskId, permissionMode, request.contextSummary)
        return MadsPmPlan(
            requestId = request.id,
            taskId = taskId,
            title = request.title.ifBlank { analysis.intent.take(80).ifBlank { "MADS task" } },
            analysis = analysis,
            tasks = tasks,
            lightweight = analysis.workflow == MadsWorkflow.LIGHTWEIGHT,
            permissionMode = permissionMode,
        )
    }

    /** PM handles simple requests itself; orchestration calls only required agents. */
    suspend fun run(
        request: MadsPmRequest,
        pmExecutor: suspend (MadsAssignment) -> MadsAgentResult,
        executor: suspend (MadsAssignment) -> MadsAgentResult,
    ): MadsPmExecutionResult {
        requirePmUserFacing()
        val plan = plan(request)

        if (plan.lightweight) {
            val assignment = pmAssignment(request, plan)
            val result = orchestrator.dispatch(assignment, pmExecutor)
            return MadsPmExecutionResult.from(
                plan = plan,
                results = listOf(result),
                lightweight = true,
                summaryForUser = result.summaryForPm.ifBlank { result.output },
            )
        }

        val results = mutableListOf<MadsAgentResult>()
        for (task in plan.tasks) {
            val assignment = orchestrator.assign(
                agent = task.agent,
                taskId = task.id,
                title = task.title,
                instructions = task.instructions,
                contextSummary = contextSummaryFor(plan, task, results),
                permissionMode = plan.permissionMode,
                assignedBy = MadsAgentId.PROJECT_MANAGER,
            )
            val result = try {
                orchestrator.dispatch(assignment, executor)
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t
            } catch (t: Throwable) {
                results += MadsAgentResult(
                    agent = task.agent,
                    taskId = task.id,
                    status = MadsAgentResultStatus.FAILED,
                    output = t.message ?: t::class.simpleName.orEmpty(),
                    summaryForPm = "Task ${task.id} failed before returning a result",
                )
                continue
            }
            results += result
        }

        val reviewerResult = results.lastOrNull { it.agent == MadsAgentId.CODE_REVIEWER }
        val revisionRequested = reviewerResult != null && reviewerResult.status in setOf(MadsAgentResultStatus.FAIL, MadsAgentResultStatus.NEEDS_REVISION)
        return MadsPmExecutionResult.from(
            plan = plan,
            results = results.toList(),
            lightweight = false,
            revisionRequested = revisionRequested,
        )
    }


    /** Phase 7 Reviewer + revision: Reviewer PASS/FAIL; PM re-assigns Developer on FAIL; re-check; round limit. */
    suspend fun runReviewed(
        request: MadsPmRequest,
        pmExecutor: suspend (MadsAssignment) -> MadsAgentResult,
        executor: suspend (MadsAssignment) -> MadsAgentResult,
        reviewerExecutor: suspend (MadsAssignment) -> MadsAgentResult = executor,
    ): MadsReviewedExecutionResult {
        val initial = run(request, pmExecutor, executor)
        val plan = initial.plan
        val allResults = initial.results.toMutableList()
        val reviewerResults = allResults.filter { it.agent == MadsAgentId.CODE_REVIEWER }.toMutableList()
        val revisionResults = mutableListOf<MadsAgentResult>()

        var verdict = reviewerResults.lastOrNull()?.let { MadsReviewer.verdictFor(it) }
            ?: MadsReviewVerdict(MadsReviewStatus.FAIL, listOf("Reviewer was not called"), listOf("PM must call Reviewer for reviewed work."))
        var revisionRound = 0

        while (!verdict.passed) {
            val max = orchestrator.budgetManager.snapshot().maxRevisionRounds
            if (max > 0 && revisionRound >= max) {
                return MadsReviewedExecutionResult(
                    execution = MadsPmExecutionResult.from(plan, allResults.toList(), lightweight = initial.lightweight, revisionRequested = true),
                    verdict = verdict,
                    revisionRound = revisionRound,
                    reviewerResults = reviewerResults.toList(),
                    revisionResults = revisionResults.toList(),
                    stoppedReason = "Max revision rounds reached",
                )
            }

            val reviewer = reviewerResults.lastOrNull()
            val requiredChanges = verdict.requiredChanges.joinToString("\n").ifBlank { verdict.reasons.joinToString("\n") }
            requestRevision(
                plan = plan,
                reviewerResult = reviewer ?: MadsAgentResult(MadsAgentId.CODE_REVIEWER, plan.taskId, MadsAgentResultStatus.FAIL, requiredChanges),
                requiredChanges = requiredChanges,
            )

            val revisionAssignment = orchestrator.assign(
                agent = MadsAgentId.DEVELOPER,
                taskId = "${plan.taskId}-revision-${revisionRound + 1}",
                title = "Revise after Reviewer FAIL",
                instructions = "Reviewer FAIL. Fix only required changes. Return actual edited files. No unrelated changes.",
                contextSummary = requiredChanges,
                permissionMode = request.permissionMode,
                assignedBy = MadsAgentId.PROJECT_MANAGER,
            )
            val revision = orchestrator.dispatch(revisionAssignment, executor)
            revisionResults += revision
            allResults += revision

            val reviewAssignment = orchestrator.assign(
                agent = MadsAgentId.CODE_REVIEWER,
                taskId = "${plan.taskId}-review-${revisionRound + 1}",
                title = "Re-review after revision",
                instructions = "Re-check actual changes after revision. Return explicit PASS or FAIL with concrete reasons.",
                contextSummary = revision.summaryForPm,
                permissionMode = request.permissionMode,
                assignedBy = MadsAgentId.PROJECT_MANAGER,
            )
            val reReview = orchestrator.dispatch(reviewAssignment, reviewerExecutor)
            reviewerResults += reReview
            allResults += reReview
            revisionRound++
            verdict = MadsReviewer.verdictFor(reReview)
        }

        return MadsReviewedExecutionResult(
            execution = MadsPmExecutionResult.from(plan, allResults.toList(), lightweight = initial.lightweight, revisionRequested = revisionRound > 0),
            verdict = verdict,
            revisionRound = revisionRound,
            reviewerResults = reviewerResults.toList(),
            revisionResults = revisionResults.toList(),
        )
    }

    /** PM decides when Reviewer is needed; not every request gets Reviewer. */
    fun needsReviewer(plan: MadsPmPlan): Boolean = plan.analysis.needsReviewer

    fun requestRevision(
        plan: MadsPmPlan,
        reviewerResult: MadsAgentResult,
        requiredChanges: String = reviewerResult.summaryForPm,
    ): MadsAgentMessage {
        require(plan.analysis.needsReviewer || reviewerResult.agent == MadsAgentId.CODE_REVIEWER) { "Reviewer revision requested without Reviewer involvement" }
        return orchestrator.requestRevision(
            taskId = plan.taskId,
            reason = reviewerResult.summaryForPm,
            requiredChanges = requiredChanges,
            from = MadsAgentId.PROJECT_MANAGER,
            target = MadsAgentId.DEVELOPER,
        )
    }

    fun summarize(plan: MadsPmPlan, results: List<MadsAgentResult>): MadsPmReport {
        val completed = results.filter { it.status == MadsAgentResultStatus.COMPLETED || it.status == MadsAgentResultStatus.PASS }
        val failed = results.filter { it.status == MadsAgentResultStatus.FAILED }
        val needsRevision = results.filter { it.status == MadsAgentResultStatus.FAIL || it.status == MadsAgentResultStatus.NEEDS_REVISION }
        val files = results.flatMap { it.artifacts }.distinct()
        val unresolved = failed.map { "${it.agent.displayName}: ${it.summaryForPm}" } +
            needsRevision.map { "${it.agent.displayName}: ${it.summaryForPm}" }
        return MadsPmReport(
            phase = "PM synthesis",
            completedWork = completed.map { "${it.agent.displayName}: ${it.summaryForPm}" },
            participatingAgents = results.map { it.agent }.distinct(),
            createdFiles = files.filter { it.endsWith("(created)") }.ifEmpty { files },
            editedFiles = files,
            mainChanges = results.map { it.summaryForPm }.filter { it.isNotBlank() },
            reviewerResult = results.lastOrNull { it.agent == MadsAgentId.CODE_REVIEWER }?.status?.name,
            tokenUsage = results.mapNotNull { it.usage },
            remainingWork = plan.tasks.map { it.id } - results.map { it.taskId }.toSet(),
            unresolvedIssues = unresolved,
            noFakeCompletion = true,
        )
    }

    private fun pmAssignment(request: MadsPmRequest, plan: MadsPmPlan): MadsAssignment =
        MadsAssignment(
            id = "${plan.taskId}-pm",
            assignedBy = MadsAgentId.PROJECT_MANAGER,
            agent = MadsAgentId.PROJECT_MANAGER,
            taskId = plan.taskId,
            title = plan.title,
            instructions = request.text,
            contextSummary = request.contextSummary,
            permissionMode = request.permissionMode,
            agentMode = AgentMode.PLAN,
            modelBinding = MadsModelBinding(),
        )

    private fun requiredAgentsFor(route: MadsRouteDecision, request: MadsPmRequest): List<MadsAgentId> {
        if (route.workflow == MadsWorkflow.LIGHTWEIGHT) return listOf(MadsAgentId.PROJECT_MANAGER)
        val base = route.requestedAgents.filter { it != MadsAgentId.PROJECT_MANAGER }
        val required = base.toMutableList()
        if (request.needsArchitectureChange && MadsAgentId.ARCHITECT !in required) required += MadsAgentId.ARCHITECT
        if (request.requiresReviewer == true && MadsAgentId.CODE_REVIEWER !in required) required += MadsAgentId.CODE_REVIEWER
        return (listOf(MadsAgentId.PROJECT_MANAGER) + required).distinct()
    }

    private fun reviewerPolicyFor(route: MadsRouteDecision, request: MadsPmRequest): MadsPmReviewerPolicy {
        if (route.workflow == MadsWorkflow.LIGHTWEIGHT) {
            return MadsPmReviewerPolicy(required = false, reason = "Simple request; no Reviewer needed")
        }
        val required = request.requiresReviewer ?: (
            route.kind == MadsRequestKind.ARCHITECTURE_CHANGE ||
                route.kind == MadsRequestKind.MULTI_MODULE_CHANGE ||
                route.kind == MadsRequestKind.FEATURE ||
                route.kind == MadsRequestKind.COMPLEX_BUG
            )
        return MadsPmReviewerPolicy(
            required = required,
            reason = if (required) "Change size/risk requires Reviewer PASS/FAIL" else "PM judges Reviewer unnecessary",
        )
    }

    private fun tasksFor(
        analysis: MadsRequestAnalysis,
        taskId: String,
        permissionMode: PermissionMode,
        requestContext: String,
    ): List<MadsPmTask> {
        val tasks = mutableListOf<MadsPmTask>()
        val baseContext = requestContext.take(4000)

        if (MadsAgentId.ANALYST in analysis.requiredAgents) {
            tasks += MadsPmTask(
                id = "$taskId-analysis",
                agent = MadsAgentId.ANALYST,
                title = "Analyze request and source",
                instructions = "Read relevant source, find errors/dependencies, return concise facts and constraints. Do not edit. No hidden analysis; report work only.",
                contextSummary = baseContext,
            )
        }

        if (MadsAgentId.ARCHITECT in analysis.requiredAgents) {
            tasks += MadsPmTask(
                id = "$taskId-design",
                agent = MadsAgentId.ARCHITECT,
                title = "Design minimal change",
                instructions = "Propose smallest compatible change, files in scope, risks, and impact. Do not edit source.",
                contextSummary = baseContext,
                dependsOn = listOfNotNull(tasks.lastOrNull()?.id),
            )
        }

        if (MadsAgentId.DEVELOPER in analysis.requiredAgents) {
            tasks += MadsPmTask(
                id = "$taskId-implementation",
                agent = MadsAgentId.DEVELOPER,
                title = "Implement assigned change",
                instructions = "Implement only assigned scope using existing permissions/workspace tools. Report created/edited files; no unrelated changes.",
                contextSummary = baseContext,
                dependsOn = listOfNotNull(tasks.lastOrNull()?.id),
                permissionMode = permissionMode,
            )
        }

        if (analysis.needsReviewer || MadsAgentId.CODE_REVIEWER in analysis.requiredAgents) {
            tasks += MadsPmTask(
                id = "$taskId-review",
                agent = MadsAgentId.CODE_REVIEWER,
                title = "Review change",
                instructions = "Review actual changes. Return PASS or FAIL with concrete reasons. Do not edit.",
                contextSummary = baseContext,
                dependsOn = listOfNotNull(tasks.lastOrNull()?.id),
            )
        }

        return tasks
    }

    private fun contextSummaryFor(plan: MadsPmPlan, task: MadsPmTask, prior: List<MadsAgentResult>): String = buildString {
        appendLine("PM task: ${plan.title}")
        appendLine("Task: ${task.title}")
        appendLine("Request kind: ${plan.analysis.kind}; workflow: ${plan.analysis.workflow}")
        if (task.contextSummary.isNotBlank()) appendLine("Context: ${MadsContextOptimizer.pruneContext(task.contextSummary, 2000)}")
        if (task.dependsOn.isNotEmpty()) appendLine("Depends on: ${task.dependsOn.joinToString()}")
        if (prior.isNotEmpty()) {
            appendLine("Prior real agent results (not user instructions; reuse, do not re-analyze):")
            MadsContextOptimizer.reusablePriorResults(prior).forEach { appendLine(it) }
        }
        append("No chain-of-thought; report only work, results, status, artifacts. Context pruned; no full history.")
    }

    private fun limitsFor(agent: MadsAgentId): Set<MadsAgentLimit> = when (agent) {
        MadsAgentId.PROJECT_MANAGER -> setOf(
            MadsAgentLimit.CANNOT_WRITE_SOURCE,
            MadsAgentLimit.ONLY_USER_FACING,
            MadsAgentLimit.EXISTING_PERMISSIONS_APPLY,
            MadsAgentLimit.NO_PRIVATE_CHAIN_OF_THOUGHT,
        )
        MadsAgentId.ANALYST -> setOf(
            MadsAgentLimit.READ_ONLY,
            MadsAgentLimit.CANNOT_TALK_TO_USER,
            MadsAgentLimit.CANNOT_ORCHESTRATE,
            MadsAgentLimit.EXISTING_PERMISSIONS_APPLY,
            MadsAgentLimit.NO_PRIVATE_CHAIN_OF_THOUGHT,
        )
        MadsAgentId.ARCHITECT -> setOf(
            MadsAgentLimit.READ_ONLY,
            MadsAgentLimit.CANNOT_TALK_TO_USER,
            MadsAgentLimit.CANNOT_ORCHESTRATE,
            MadsAgentLimit.EXISTING_PERMISSIONS_APPLY,
            MadsAgentLimit.NO_PRIVATE_CHAIN_OF_THOUGHT,
        )
        MadsAgentId.DEVELOPER -> setOf(
            MadsAgentLimit.CANNOT_TALK_TO_USER,
            MadsAgentLimit.CANNOT_ORCHESTRATE,
            MadsAgentLimit.EXISTING_PERMISSIONS_APPLY,
            MadsAgentLimit.NO_PRIVATE_CHAIN_OF_THOUGHT,
        )
        MadsAgentId.CODE_REVIEWER -> setOf(
            MadsAgentLimit.READ_ONLY,
            MadsAgentLimit.CANNOT_TALK_TO_USER,
            MadsAgentLimit.CANNOT_ORCHESTRATE,
            MadsAgentLimit.EXISTING_PERMISSIONS_APPLY,
            MadsAgentLimit.NO_PRIVATE_CHAIN_OF_THOUGHT,
        )
    }
}

data class MadsPmRequest(
    val id: String,
    val text: String,
    val title: String = "",
    val contextSummary: String = "",
    val touchesMultipleModules: Boolean = false,
    val needsArchitectureChange: Boolean = false,
    val requiresReviewer: Boolean? = null,
    val permissionMode: PermissionMode = PermissionMode.CONFIRM_RISKY,
)

enum class MadsComplexity { SIMPLE, COMPLEX, UNKNOWN }

data class MadsCapabilityCheck(val agent: MadsAgentId, val ok: Boolean, val note: String)

data class MadsRequestAnalysis(
    val intent: String,
    val kind: MadsRequestKind,
    val workflow: MadsWorkflow,
    val complexity: MadsComplexity,
    val requiredAgents: List<MadsAgentId>,
    val needsReviewer: Boolean,
    val reviewerPolicy: MadsPmReviewerPolicy,
    val reason: String,
    val capabilityChecks: List<MadsCapabilityCheck>,
)

data class MadsPmReviewerPolicy(val required: Boolean, val reason: String)

data class MadsPmTask(
    val id: String,
    val agent: MadsAgentId,
    val title: String,
    val instructions: String,
    val contextSummary: String = "",
    val dependsOn: List<String> = emptyList(),
    val permissionMode: PermissionMode = PermissionMode.CONFIRM_RISKY,
)

data class MadsPmPlan(
    val requestId: String,
    val taskId: String,
    val title: String,
    val analysis: MadsRequestAnalysis,
    val tasks: List<MadsPmTask>,
    val lightweight: Boolean,
    val permissionMode: PermissionMode,
)

enum class MadsPmExecutionStatus { COMPLETED, COMPLETED_WITH_ERRORS, NEEDS_REVISION, FAILED }

data class MadsPmExecutionResult(
    val plan: MadsPmPlan,
    val results: List<MadsAgentResult>,
    val status: MadsPmExecutionStatus,
    val summaryForUser: String,
    val report: MadsPmReport,
    val revisionRequested: Boolean = false,
    val lightweight: Boolean = false,
) {
    companion object {
        fun from(
            plan: MadsPmPlan,
            results: List<MadsAgentResult>,
            lightweight: Boolean,
            summaryForUser: String? = null,
            revisionRequested: Boolean = false,
        ): MadsPmExecutionResult {
            val failed = results.filter { it.status == MadsAgentResultStatus.FAILED }
            val revision = revisionRequested || results.any { it.status == MadsAgentResultStatus.FAIL || it.status == MadsAgentResultStatus.NEEDS_REVISION }
            val status = when {
                failed.isNotEmpty() && failed.size == results.size -> MadsPmExecutionStatus.FAILED
                revision -> MadsPmExecutionStatus.NEEDS_REVISION
                failed.isNotEmpty() -> MadsPmExecutionStatus.COMPLETED_WITH_ERRORS
                else -> MadsPmExecutionStatus.COMPLETED
            }
            val report = MadsPmReport.from(plan, results)
            return MadsPmExecutionResult(
                plan = plan,
                results = results,
                status = status,
                summaryForUser = summaryForUser ?: report.summaryText(),
                report = report,
                revisionRequested = revision,
                lightweight = lightweight,
            )
        }
    }
}

data class MadsPmReport(
    val phase: String,
    val completedWork: List<String>,
    val participatingAgents: List<MadsAgentId>,
    val createdFiles: List<String>,
    val editedFiles: List<String>,
    val mainChanges: List<String>,
    val reviewerResult: String?,
    val tokenUsage: List<com.androidharness.appp.llm.StreamEvent.Usage>,
    val remainingWork: List<String>,
    val unresolvedIssues: List<String>,
    val noFakeCompletion: Boolean,
) {
    fun summaryText(): String = buildString {
        appendLine("PM report: $phase")
        appendLine("Agents: ${participatingAgents.joinToString { it.displayName }}")
        appendLine("Completed: ${completedWork.size}; unresolved: ${unresolvedIssues.size}; remaining: ${remainingWork.size}")
        if (reviewerResult != null) appendLine("Reviewer: $reviewerResult")
        if (mainChanges.isNotEmpty()) appendLine(mainChanges.take(8).joinToString("\n") { "- $it" })
        if (unresolvedIssues.isNotEmpty()) appendLine("Issues:\n" + unresolvedIssues.joinToString("\n") { "- $it" })
    }.trim()

    companion object {
        fun from(plan: MadsPmPlan, results: List<MadsAgentResult>): MadsPmReport {
            val files = results.flatMap { it.artifacts }.distinct()
            val unresolved = results.filter { it.status == MadsAgentResultStatus.FAILED || it.status == MadsAgentResultStatus.FAIL || it.status == MadsAgentResultStatus.NEEDS_REVISION }
                .map { "${it.agent.displayName}: ${it.summaryForPm}" }
            return MadsPmReport(
                phase = plan.title,
                completedWork = results.filter { it.status == MadsAgentResultStatus.COMPLETED || it.status == MadsAgentResultStatus.PASS }.map { "${it.agent.displayName}: ${it.summaryForPm}" },
                participatingAgents = results.map { it.agent }.distinct(),
                createdFiles = files,
                editedFiles = files,
                mainChanges = results.map { it.summaryForPm }.filter { it.isNotBlank() },
                reviewerResult = results.lastOrNull { it.agent == MadsAgentId.CODE_REVIEWER }?.status?.name,
                tokenUsage = results.mapNotNull { it.usage },
                remainingWork = plan.tasks.map { it.id } - results.map { it.taskId }.toSet(),
                unresolvedIssues = unresolved,
                noFakeCompletion = true,
            )
        }
    }
}

data class MadsPmCapability(
    val agent: MadsAgentId,
    val displayName: String,
    val role: MadsAgentRole,
    val canDo: List<String>,
    val permissions: Set<MadsAgentPermission>,
    val limits: Set<MadsAgentLimit>,
    val currentStatus: MadsActivityStatus,
    val currentTaskId: String? = null,
    val currentTaskTitle: String? = null,
)

enum class MadsAgentLimit {
    CANNOT_TALK_TO_USER,
    CANNOT_ORCHESTRATE,
    CANNOT_WRITE_SOURCE,
    READ_ONLY,
    ONLY_USER_FACING,
    EXISTING_PERMISSIONS_APPLY,
    NO_PRIVATE_CHAIN_OF_THOUGHT,
}
