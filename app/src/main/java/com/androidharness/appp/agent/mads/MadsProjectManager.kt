package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.AgentMode
import com.androidharness.appp.agent.PermissionMode
import kotlinx.coroutines.CancellationException

/**
 * Project Manager orchestration.
 *
 * PM is the only agent that answers the user. It plans real work, assigns only
 * the agents that add value, executes independent tasks together, reviews the
 * result, asks for revisions, and writes the final answer. It never invents
 * progress and never bypasses the app permission system.
 */
class MadsProjectManager(
    private val orchestrator: MadsAgentOrchestrator = MadsAgentOrchestrator(),
    private val executorProvider: (suspend (MadsAssignment) -> MadsAgentResult)? = null,
) {
    private val communication = MadsAgentCommunication(orchestrator)
    val activityManager: MadsAgentActivityManager get() = orchestrator.activityManager
    val budgetManager: MadsAgentBudgetManager get() = orchestrator.budgetManager
    val runtime: MadsAgentRuntime get() = orchestrator.runtimeManager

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
                enabled = entry.enabled,
                canDo = entry.responsibilities,
                limits = limitsFor(entry.id),
                currentStatus = entry.status,
                currentTaskId = entry.currentTaskId,
                currentTaskTitle = entry.currentTaskTitle,
            )
        }

    fun budgetSnapshot(): MadsBudgetSnapshot = orchestrator.budgetManager.snapshot()

    fun setTokenBudget(settings: MadsTokenBudgetSettings) {
        orchestrator.budgetManager.setTokenBudget(settings)
    }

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
                MadsCapabilityCheck(agent, ok = orchestrator.registry.isEnabled(agent), note = limitsFor(agent).joinToString("; ") { it.name })
            },
        )
    }

    /** PM splits orchestration work into small tasks; no agent is called mechanically. */
    fun plan(request: MadsPmRequest): MadsPmPlan {
        val analysis = analyzeRequest(request)
        val taskId = request.id.ifBlank { "mads-task" }
        val tasks = if (analysis.workflow == MadsWorkflow.LIGHTWEIGHT) {
            emptyList()
        } else {
            tasksFor(analysis, taskId, request)
        }
        return MadsPmPlan(
            requestId = request.id,
            taskId = taskId,
            title = request.title.ifBlank { analysis.intent.take(80).ifBlank { "MADS task" } },
            analysis = analysis,
            tasks = tasks,
            lightweight = analysis.workflow == MadsWorkflow.LIGHTWEIGHT,
            permissionMode = request.permissionMode,
        )
    }

    /**
     * Executes the plan. Tasks whose dependencies are satisfied run together,
     * capped by the runtime gate; a failed agent becomes a FAILED result and
     * never stops the rest of the system.
     */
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
            val execution = MadsPmExecutionResult.from(
                plan = plan,
                results = listOf(result),
                lightweight = true,
                summaryForUser = result.summaryForPm.ifBlank { result.output },
            )
            return if (result.output.isNotBlank() && result.status != MadsAgentResultStatus.FAILED) {
                execution.copy(finalAgent = result.agent, finalModel = result.model)
            } else execution
        }

        val results = mutableListOf<MadsAgentResult>()
        val remaining = plan.tasks.toMutableList()
        var stoppedReason: String? = null

        while (remaining.isNotEmpty()) {
            val completedIds = results.map { it.taskId }.toSet()
            val ready = remaining.filter { task -> task.dependsOn.all { it in completedIds } }
            if (ready.isEmpty()) {
                stoppedReason = "Task dependency graph could not advance"
                break
            }
            val batch = ready.take(orchestrator.runtime.maxConcurrency)
            val assignments = batch.map { task ->
                orchestrator.assign(
                    agent = task.agent,
                    taskId = task.id,
                    title = task.title,
                    instructions = task.instructions,
                    contextSummary = contextSummaryFor(plan, task, results),
                    permissionMode = task.permissionMode,
                    agentMode = task.agentMode,
                    scopePaths = task.scopePaths,
                    assignedBy = MadsAgentId.PROJECT_MANAGER,
                )
            }
            val batchResults = try {
                if (assignments.size == 1) listOf(orchestrator.dispatch(assignments.single(), executor))
                else orchestrator.dispatchAll(assignments, executor)
            } catch (t: CancellationException) {
                throw t
            } catch (t: MadsBudgetExhausted) {
                stoppedReason = t.message
                break
            }
            results += batchResults
            remaining.removeAll { task -> batch.any { it.id == task.id } }
        }

        val reviewerResult = results.lastOrNull { it.agent == MadsAgentId.CODE_REVIEWER }
        val revisionRequested = reviewerResult != null &&
            MadsReviewer.verdictFor(reviewerResult).blocked
        return MadsPmExecutionResult.from(
            plan = plan,
            results = results.toList(),
            lightweight = false,
            revisionRequested = revisionRequested,
            stoppedReason = stoppedReason,
        )
    }

    /**
     * Full reviewed workflow: PM plan -> agents -> Reviewer verdict ->
     * request_revision -> Developer fix -> re-review, bounded by budget.
     * PM then writes the final answer through its own model.
     */
    suspend fun runReviewed(
        request: MadsPmRequest,
        pmExecutor: suspend (MadsAssignment) -> MadsAgentResult,
        executor: suspend (MadsAssignment) -> MadsAgentResult,
        /** PM model drives the workflow via mads_delegate instead of the keyword planner. */
        modelDriven: Boolean = false,
        workerResults: () -> List<MadsAgentResult> = { emptyList() },
        revisionRounds: () -> Int = { 0 },
    ): MadsReviewedExecutionResult {
        if (modelDriven) {
            return runModelDriven(request, pmExecutor, workerResults, revisionRounds)
        }
        val initial = run(request, pmExecutor, executor)
        val plan = initial.plan
        val allResults = initial.results.toMutableList()
        val reviewerResults = allResults.filter { it.agent == MadsAgentId.CODE_REVIEWER }.toMutableList()
        val revisionResults = mutableListOf<MadsAgentResult>()

        var verdict = reviewerResults.lastOrNull()?.let { MadsReviewer.verdictFor(it) }
            ?: MadsReviewVerdict(MadsReviewStatus.UNVERIFIED, listOf("Reviewer was not called"))
        var revisionRound = 0
        var stoppedReason = initial.stoppedReason

        if (initial.lightweight) {
            return MadsReviewedExecutionResult(
                execution = initial,
                verdict = verdict,
                revisionRound = 0,
                reviewerResults = emptyList(),
                revisionResults = emptyList(),
            )
        }

        while (!verdict.passed && verdict.blocked && stoppedReason == null) {
            val max = orchestrator.budgetManager.limits().maxRevisionRounds
            if (max > 0 && revisionRound >= max) {
                stoppedReason = "Max revision rounds reached"
                break
            }
            if (!orchestrator.budgetManager.canAfford(MadsAgentId.DEVELOPER)) {
                stoppedReason = "Token budget is not enough for another revision"
                break
            }
            try {
                requestRevision(plan, verdict)
            } catch (t: MadsBudgetExhausted) {
                stoppedReason = t.message
                break
            }

            val revisionAssignment = orchestrator.assign(
                agent = MadsAgentId.DEVELOPER,
                taskId = "${plan.taskId}-revision-${revisionRound + 1}",
                title = "Revise after Reviewer ${verdict.status.name}",
                instructions = "The Code Reviewer returned ${verdict.status.name}. Fix only the required changes, " +
                    "verify them, and report the edited files. Do not make unrelated changes.",
                contextSummary = verdict.reasons.joinToString("\n") + "\n" + verdict.requiredChanges.joinToString("\n"),
                permissionMode = request.permissionMode,
                agentMode = request.agentMode,
                scopePaths = revisionScope(plan, request),
                revisionRound = revisionRound + 1,
                assignedBy = MadsAgentId.PROJECT_MANAGER,
            )
            val revision = try {
                orchestrator.dispatch(revisionAssignment, executor)
            } catch (t: CancellationException) {
                throw t
            } catch (t: MadsBudgetExhausted) {
                stoppedReason = t.message
                break
            }
            revisionResults += revision
            allResults += revision

            val reviewAssignment = orchestrator.assign(
                agent = MadsAgentId.CODE_REVIEWER,
                taskId = "${plan.taskId}-review-${revisionRound + 1}",
                title = "Re-review after revision",
                instructions = "Re-check the actual changes after the revision. Return exactly one verdict " +
                    "(PASS, FAIL, NEEDS REVISION or UNVERIFIED) with concrete reasons.",
                contextSummary = revision.summaryForPm,
                permissionMode = request.permissionMode,
                revisionRound = revisionRound + 1,
                assignedBy = MadsAgentId.PROJECT_MANAGER,
            )
            val reReview = try {
                orchestrator.dispatch(reviewAssignment, executor)
            } catch (t: CancellationException) {
                throw t
            } catch (t: MadsBudgetExhausted) {
                stoppedReason = t.message
                break
            }
            reviewerResults += reReview
            allResults += reReview
            revisionRound++
            verdict = MadsReviewer.verdictFor(reReview)
        }

        val execution = MadsPmExecutionResult.from(
            plan = plan,
            results = allResults.toList(),
            lightweight = false,
            revisionRequested = revisionRound > 0,
            stoppedReason = stoppedReason,
            verdict = verdict,
        )
        val synthesized = synthesize(request, execution, pmExecutor)
        return MadsReviewedExecutionResult(
            execution = synthesized,
            verdict = verdict,
            revisionRound = revisionRound,
            reviewerResults = reviewerResults.toList(),
            revisionResults = revisionResults.toList(),
            stoppedReason = stoppedReason,
        )
    }

    /** PM model decides the workflow and calls workers through mads_delegate. */
    private suspend fun runModelDriven(
        request: MadsPmRequest,
        pmExecutor: suspend (MadsAssignment) -> MadsAgentResult,
        workerResults: () -> List<MadsAgentResult>,
        revisionRounds: () -> Int,
    ): MadsReviewedExecutionResult {
        val plan = plan(request)
        val pmAssignment = pmAssignment(request, plan).copy(
            title = "Analyse and answer",
            instructions = pmModelDrivenBrief(request),
            contextSummary = request.contextSummary,
            agentMode = AgentMode.ACT,
            naturalChat = false,
        )
        val pmResult = orchestrator.dispatch(pmAssignment, pmExecutor)
        val workers = workerResults()
        val results = listOf(pmResult) + workers
        val answer = pmResult.output.takeIf { it.isNotBlank() && pmResult.status != MadsAgentResultStatus.FAILED }
        val execution = MadsPmExecutionResult.from(
            plan = plan,
            results = results,
            lightweight = workers.isEmpty(),
            summaryForUser = answer ?: pmResult.summaryForPm.ifBlank { pmResult.output },
            revisionRequested = workers.any { it.revisionRound > 0 },
            stoppedReason = if (answer == null) "PM could not produce the final answer" else null,
        ).copy(finalAgent = pmResult.agent, finalModel = pmResult.model)
        val reviewerResults = workers.filter { it.agent == MadsAgentId.CODE_REVIEWER }
        val verdict = reviewerResults.lastOrNull()?.let { MadsReviewer.verdictFor(it) }
            ?: MadsReviewVerdict(MadsReviewStatus.UNVERIFIED, listOf("Reviewer was not called"))
        return MadsReviewedExecutionResult(
            execution = execution,
            verdict = verdict,
            revisionRound = revisionRounds(),
            reviewerResults = reviewerResults,
            revisionResults = workers.filter { it.agent == MadsAgentId.DEVELOPER && it.revisionRound > 0 },
            stoppedReason = execution.stoppedReason,
        )
    }

    private fun pmModelDrivenBrief(request: MadsPmRequest): String = buildString {
        appendLine("User request:")
        appendLine(MadsContextOptimizer.pruneContext(request.text, 2_000))
        if (request.contextSummary.isNotBlank()) {
            appendLine()
            appendLine("Recent conversation (context only; current request wins):")
            appendLine(MadsContextOptimizer.pruneContext(request.contextSummary, 3_000))
        }
        appendLine()
        appendLine("First analyse the request. For simple chat or a request with no real task, answer directly and do not call mads_delegate.")
        appendLine("For real work, call mads_delegate with agent=ANALYST or ARCHITECT to investigate/design, then agent=DEVELOPER to implement.")
        appendLine("When code changed, call agent=CODE_REVIEWER and require exactly one verdict: PASS, FAIL, NEEDS REVISION or UNVERIFIED.")
        appendLine("If the verdict blocks the work, call DEVELOPER again with revision_round=1 and the required changes, then re-review.")
        appendLine("Reuse worker results; never repeat the same task. Report real files, verification and unresolved issues. Do not reveal private chain-of-thought.")
        appendLine()
        append("Answer the user yourself in their language, matching their tone. Only you talk to the user.")
    }

    /** PM writes the final user answer from compact results, not full transcripts. */
    private suspend fun synthesize(
        request: MadsPmRequest,
        execution: MadsPmExecutionResult,
        pmExecutor: suspend (MadsAssignment) -> MadsAgentResult,
    ): MadsPmExecutionResult {
        val brief = MadsContextOptimizer.pmSynthesisBrief(
            request.text,
            execution.results,
            execution.verdict,
            status = execution.status.name,
            stoppedReason = execution.stoppedReason,
        )
        val assignment = MadsAssignment(
            id = "${execution.plan.taskId}-synthesis",
            assignedBy = MadsAgentId.PROJECT_MANAGER,
            agent = MadsAgentId.PROJECT_MANAGER,
            taskId = "${execution.plan.taskId}-synthesis",
            title = "Final answer",
            instructions = brief,
            permissionMode = request.permissionMode,
            agentMode = AgentMode.ACT,
            modelBinding = orchestrator.registry.require(MadsAgentId.PROJECT_MANAGER).modelBinding,
        )
        val answer = try {
            orchestrator.dispatch(assignment, pmExecutor)
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            null
        }
        val pm = answer?.takeIf { it.output.isNotBlank() && it.status != MadsAgentResultStatus.FAILED }
        return if (pm != null) execution.copy(
            summaryForUser = pm.output,
            finalAgent = pm.agent,
            finalModel = pm.model,
        ) else {
            // PM could not produce the final answer; keep the deterministic PM
            // report and never hide why work stopped or which agents failed.
            val stopped = execution.stoppedReason?.let { "\nStopped: $it" }.orEmpty()
            execution.copy(summaryForUser = execution.summaryForUser.trim() + stopped)
        }
    }

    /** PM decides when Reviewer is needed; not every request gets Reviewer. */
    fun needsReviewer(plan: MadsPmPlan): Boolean = plan.analysis.needsReviewer

    fun requestRevision(plan: MadsPmPlan, verdict: MadsReviewVerdict): MadsAgentMessage {
        val message = communication.requestRevision(
            from = MadsAgentId.PROJECT_MANAGER,
            target = MadsAgentId.DEVELOPER,
            taskId = plan.taskId,
            reason = verdict.reasons.joinToString("\n"),
            requiredChanges = verdict.requiredChanges.joinToString("\n"),
        )
        return message
    }

    fun summarize(plan: MadsPmPlan, results: List<MadsAgentResult>): MadsPmReport =
        MadsPmReport.from(plan, results)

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
            agentMode = AgentMode.ACT,
            modelBinding = orchestrator.registry.require(MadsAgentId.PROJECT_MANAGER).modelBinding,
            scopePaths = request.declaredPaths,
            naturalChat = plan.lightweight,
        )

    private fun requiredAgentsFor(route: MadsRouteDecision, request: MadsPmRequest): List<MadsAgentId> {
        if (route.workflow == MadsWorkflow.LIGHTWEIGHT) return listOf(MadsAgentId.PROJECT_MANAGER)
        val required = route.suggestedAgents.toMutableList()
        if (request.needsArchitectureChange && MadsAgentId.ARCHITECT !in required) required += MadsAgentId.ARCHITECT
        if (request.requiresReviewer == true && MadsAgentId.CODE_REVIEWER !in required) required += MadsAgentId.CODE_REVIEWER
        // Budget mode limits how many helpers one request may use.
        val helperLimit = orchestrator.budgetManager.limits().helperLimit()
        return (listOf(MadsAgentId.PROJECT_MANAGER) + required.take(helperLimit)).distinct()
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
            reason = if (required) "Change size/risk requires a Reviewer verdict" else "PM judges Reviewer unnecessary",
        )
    }

    private fun tasksFor(analysis: MadsRequestAnalysis, taskId: String, request: MadsPmRequest): List<MadsPmTask> {
        val tasks = mutableListOf<MadsPmTask>()
        val baseContext = MadsContextOptimizer.pruneContext(request.contextSummary, 2_000)
        val analysisAgent = MadsAgentId.ANALYST.takeIf { it in analysis.requiredAgents }
        val architectAgent = MadsAgentId.ARCHITECT.takeIf { it in analysis.requiredAgents }
        val developerAgent = MadsAgentId.DEVELOPER.takeIf { it in analysis.requiredAgents }
        val reviewerAgent = MadsAgentId.CODE_REVIEWER.takeIf {
            analysis.needsReviewer || it in analysis.requiredAgents
        }

        if (analysisAgent != null) {
            tasks += MadsPmTask(
                id = "$taskId-analysis",
                agent = analysisAgent,
                title = "Analyse request and source",
                instructions = "Read the relevant source, trace dependencies and find root causes. " +
                    "Verify with tools instead of guessing. Return facts, evidence, risks and recommendations. " +
                    "Do not make unrelated changes.",
                contextSummary = baseContext,
            )
        }
        if (architectAgent != null) {
            tasks += MadsPmTask(
                id = "$taskId-design",
                agent = architectAgent,
                title = "Design the minimal change",
                instructions = "Propose the smallest compatible design: components, interfaces, files in scope, " +
                    "impact and regression risks. Reuse existing AndroidHarness components. Do not make unrelated changes.",
                contextSummary = baseContext,
                dependsOn = listOfNotNull(tasks.lastOrNull()?.id),
            )
        }
        if (developerAgent != null) {
            tasks += MadsPmTask(
                id = "$taskId-implementation",
                agent = developerAgent,
                title = "Implement the assigned change",
                instructions = "Implement only the assigned scope with the real tools. Read before editing, " +
                    "reuse existing components, and report every changed file plus verification results.",
                contextSummary = baseContext,
                dependsOn = listOfNotNull(tasks.lastOrNull()?.id),
                permissionMode = request.permissionMode,
                agentMode = request.agentMode,
                scopePaths = request.declaredPaths,
            )
        }
        if (reviewerAgent != null) {
            tasks += MadsPmTask(
                id = "$taskId-review",
                agent = reviewerAgent,
                title = "Review the change",
                instructions = "Review the actual change and affected modules. Return exactly one verdict " +
                    "(PASS, FAIL, NEEDS REVISION or UNVERIFIED) with concrete reasons and fixes. Do not edit.",
                contextSummary = baseContext,
                dependsOn = listOfNotNull(tasks.lastOrNull()?.id),
            )
        }
        return tasks
    }

    private fun revisionScope(plan: MadsPmPlan, request: MadsPmRequest): List<String> =
        (request.declaredPaths + plan.tasks.flatMap { it.scopePaths }).distinct()

    private fun contextSummaryFor(plan: MadsPmPlan, task: MadsPmTask, prior: List<MadsAgentResult>): String = buildString {
        appendLine("PM task: ${plan.title}")
        appendLine("Task: ${task.title}")
        appendLine("Request kind: ${plan.analysis.kind}; workflow: ${plan.analysis.workflow}")
        if (task.contextSummary.isNotBlank()) appendLine("Context: ${MadsContextOptimizer.pruneContext(task.contextSummary, 2_000)}")
        if (task.dependsOn.isNotEmpty()) appendLine("Depends on: ${task.dependsOn.joinToString()}")
        val relevant = prior.filter { it.taskId in task.dependsOn }
        if (relevant.isNotEmpty()) {
            appendLine("Prior real agent results (reuse them; do not re-analyse the same thing):")
            MadsContextOptimizer.reusablePriorResults(relevant).forEach { appendLine(it) }
        }
        append("Report only work, results, status and artifacts. No private chain-of-thought. Context is pruned; no full chat history.")
    }

    private fun limitsFor(agent: MadsAgentId): Set<MadsAgentLimit> = when (agent) {
        MadsAgentId.PROJECT_MANAGER -> setOf(
            MadsAgentLimit.ONLY_USER_FACING,
            MadsAgentLimit.EXISTING_PERMISSIONS_APPLY,
            MadsAgentLimit.NO_PRIVATE_CHAIN_OF_THOUGHT,
        )
        MadsAgentId.CODE_REVIEWER -> setOf(
            MadsAgentLimit.CANNOT_TALK_TO_USER,
            MadsAgentLimit.CANNOT_ORCHESTRATE,
            MadsAgentLimit.EXISTING_PERMISSIONS_APPLY,
            MadsAgentLimit.NO_PRIVATE_CHAIN_OF_THOUGHT,
        )
        else -> setOf(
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
    /** PLAN keeps every agent read-only; ACT lets them use tools. */
    val agentMode: AgentMode = AgentMode.ACT,
    /** Files the request is expected to touch; used for per-path write leases. */
    val declaredPaths: List<String> = emptyList(),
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
    val agentMode: AgentMode = AgentMode.ACT,
    val scopePaths: List<String> = emptyList(),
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

enum class MadsPmExecutionStatus { COMPLETED, COMPLETED_WITH_ERRORS, NEEDS_REVISION, FAILED, STOPPED }

data class MadsPmExecutionResult(
    val plan: MadsPmPlan,
    val results: List<MadsAgentResult>,
    val status: MadsPmExecutionStatus,
    val summaryForUser: String,
    val report: MadsPmReport,
    val revisionRequested: Boolean = false,
    val lightweight: Boolean = false,
    val stoppedReason: String? = null,
    val verdict: MadsReviewVerdict? = null,
    val finalAgent: MadsAgentId? = null,
    val finalModel: String = "",
) {
    companion object {
        fun from(
            plan: MadsPmPlan,
            results: List<MadsAgentResult>,
            lightweight: Boolean,
            summaryForUser: String? = null,
            revisionRequested: Boolean = false,
            stoppedReason: String? = null,
            verdict: MadsReviewVerdict? = null,
        ): MadsPmExecutionResult {
            val failed = results.filter { it.status == MadsAgentResultStatus.FAILED }
            val revision = revisionRequested || results.any {
                it.status == MadsAgentResultStatus.FAIL ||
                    it.status == MadsAgentResultStatus.NEEDS_REVISION ||
                    it.status == MadsAgentResultStatus.UNVERIFIED
            }
            val status = when {
                stoppedReason != null -> MadsPmExecutionStatus.STOPPED
                results.isEmpty() -> MadsPmExecutionStatus.FAILED
                failed.size == results.size -> MadsPmExecutionStatus.FAILED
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
                stoppedReason = stoppedReason,
                verdict = verdict,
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
    val noFakeCompletion: Boolean = true,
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
            val unresolved = results.filter {
                it.status == MadsAgentResultStatus.FAILED ||
                    it.status == MadsAgentResultStatus.FAIL ||
                    it.status == MadsAgentResultStatus.NEEDS_REVISION ||
                    it.status == MadsAgentResultStatus.UNVERIFIED
            }.map { "${it.agent.displayName}: ${it.summaryForPm}" }
            return MadsPmReport(
                phase = plan.title,
                completedWork = results.filter {
                    it.status == MadsAgentResultStatus.COMPLETED || it.status == MadsAgentResultStatus.PASS
                }.map { "${it.agent.displayName}: ${it.summaryForPm}" },
                participatingAgents = results.map { it.agent }.distinct(),
                createdFiles = files,
                editedFiles = files,
                mainChanges = results.map { it.summaryForPm }.filter { it.isNotBlank() },
                reviewerResult = results.lastOrNull { it.agent == MadsAgentId.CODE_REVIEWER }?.status?.name,
                tokenUsage = results.mapNotNull { it.usage },
                remainingWork = plan.tasks.map { it.id } - results.map { it.taskId }.toSet(),
                unresolvedIssues = unresolved,
            )
        }
    }
}

data class MadsPmCapability(
    val agent: MadsAgentId,
    val displayName: String,
    val role: MadsAgentRole,
    val enabled: Boolean,
    val canDo: List<String>,
    val limits: Set<MadsAgentLimit>,
    val currentStatus: MadsActivityStatus,
    val currentTaskId: String? = null,
    val currentTaskTitle: String? = null,
)

enum class MadsAgentLimit {
    CANNOT_TALK_TO_USER,
    CANNOT_ORCHESTRATE,
    READ_ONLY,
    ONLY_USER_FACING,
    EXISTING_PERMISSIONS_APPLY,
    NO_PRIVATE_CHAIN_OF_THOUGHT,
}
