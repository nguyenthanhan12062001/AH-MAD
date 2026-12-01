package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.AgentMode
import com.androidharness.appp.agent.PermissionMode
import com.androidharness.appp.llm.StreamEvent
import com.androidharness.appp.workspace.WorkspaceFs
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** One unit of work handed to one agent. Instructions are the task brief only. */
data class MadsAssignment(
    val id: String,
    val assignedBy: MadsAgentId,
    val agent: MadsAgentId,
    val taskId: String,
    val title: String,
    val instructions: String,
    val contextSummary: String = "",
    val permissionMode: PermissionMode,
    val agentMode: AgentMode,
    val modelBinding: MadsModelBinding,
    /** Files this task may write; used for per-path leases, not a read restriction. */
    val scopePaths: List<String> = emptyList(),
    val revisionRound: Int = 0,
    /** PM lightweight chat: answer naturally, no rigid worker/task shell. */
    val naturalChat: Boolean = false,
)

enum class MadsAgentResultStatus { COMPLETED, FAILED, PASS, FAIL, NEEDS_REVISION, UNVERIFIED, CANCELLED }

data class MadsAgentResult(
    val agent: MadsAgentId,
    val taskId: String,
    val status: MadsAgentResultStatus,
    val output: String,
    val summaryForPm: String = output.take(2000),
    val artifacts: List<String> = emptyList(),
    val conflicts: List<MadsWorkspaceConflict> = emptyList(),
    val revisionRound: Int = 0,
    /** Existing usage accounting; no separate MADS token ledger. */
    val usage: StreamEvent.Usage? = null,
    val model: String = "",
)

/**
 * Façade over AndroidHarness execution. Actual model/tool work is injected by
 * [MadsAgentEngineExecutor] and always runs through the existing AgentEngine.
 * This class only owns assignment, permissions, budget, activity and workspace
 * leases; it never fabricates progress or results.
 */
class MadsAgentOrchestrator(
    val registry: MadsAgentRegistry = MadsAgentRegistry.Default,
    private val router: MadsAgentRouter = MadsAgentRouter(registry),
    private val permissions: MadsAgentPermissionManager = MadsAgentPermissionManager(registry),
    val activity: MadsAgentActivityManager = MadsAgentActivityManager(),
    val budget: MadsAgentBudgetManager = MadsAgentBudgetManager(),
    val runtime: MadsAgentRuntime = MadsAgentRuntime(),
    val workspaceCoordinator: MadsWorkspaceCoordinator = MadsWorkspaceCoordinator(),
    private val workspace: WorkspaceFs? = null,
) {
    val activityManager: MadsAgentActivityManager get() = activity
    val budgetManager: MadsAgentBudgetManager get() = budget
    val runtimeManager: MadsAgentRuntime get() = runtime

    fun directory(): List<MadsAgentDirectoryEntry> = registry.directory(activity.snapshot())

    fun route(requestText: String, touchesMultipleModules: Boolean = false, needsArchitectureChange: Boolean = false): MadsRouteDecision =
        router.classify(requestText, touchesMultipleModules, needsArchitectureChange)

    fun assign(
        agent: MadsAgentId,
        taskId: String,
        title: String,
        instructions: String,
        contextSummary: String = "",
        permissionMode: PermissionMode = PermissionMode.CONFIRM_RISKY,
        agentMode: AgentMode? = null,
        scopePaths: List<String> = emptyList(),
        revisionRound: Int = 0,
        assignedBy: MadsAgentId = MadsAgentId.PROJECT_MANAGER,
    ): MadsAssignment {
        permissions.require(assignedBy, MadsAgentPermission.ASSIGN_TASK)
        permissions.require(assignedBy, MadsAgentPermission.ORCHESTRATE)
        require(agent != assignedBy) { "PM assigns work; an agent does not assign itself as a worker" }
        check(registry.isEnabled(agent)) { "${agent.displayName} is disabled in Multi-Agent Settings" }
        budget.check(agent)

        val assignment = MadsAssignment(
            id = UUID.randomUUID().toString(),
            assignedBy = assignedBy,
            agent = agent,
            taskId = taskId,
            title = title,
            instructions = instructions,
            contextSummary = MadsContextOptimizer.pruneContext(contextSummary),
            permissionMode = permissionMode,
            agentMode = permissions.effectiveAgentMode(agent, agentMode),
            modelBinding = registry.require(agent).modelBinding,
            scopePaths = scopePaths.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
            revisionRound = revisionRound,
        )
        activity.update(agent, MadsActivityStatus.QUEUED, taskId, title, instructions.take(240))
        activity.emitTaskAssigned(assignment)
        return assignment
    }

    /** Only PM talks to the user. */
    fun requireUserFacing(agent: MadsAgentId) {
        check(permissions.canTalkToUser(agent)) { "${agent.displayName} cannot answer the user directly" }
    }

    /** Internal communication; no direct agent-to-user path. */
    fun message(action: MadsAgentAction): MadsAgentMessage {
        check(permissions.canPerformAction(action.from, action)) {
            "${action.from.displayName} is not allowed to ${action.actionName}"
        }
        val target = when (action) {
            is MadsAgentAction.CallAgent -> action.target
            is MadsAgentAction.ConsultAgent -> action.target
            is MadsAgentAction.HandoffAgent -> action.target
            is MadsAgentAction.RequestRevision -> action.target
            is MadsAgentAction.GetAgentStatus -> action.target ?: MadsAgentId.PROJECT_MANAGER
        }
        require(target != action.from || action is MadsAgentAction.GetAgentStatus) {
            "Self-routing is not allowed for ${action.actionName}"
        }
        budget.checkInternalRound()
        val message = MadsAgentMessage(from = action.from, to = target, taskId = action.taskId, action = action)
        activity.emitMessage(message)
        budget.recordInternalRound()
        if (action is MadsAgentAction.RequestRevision) activity.emitRevisionRequested(action)
        return message
    }

    /**
     * Executes one assignment with a concurrency permit and per-path lease.
     * A failure is returned as FAILED so the rest of the system keeps running;
     * budget exhaustion and cancellation propagate so PM can stop cleanly.
     */
    suspend fun dispatch(
        assignment: MadsAssignment,
        executor: suspend (MadsAssignment) -> MadsAgentResult,
    ): MadsAgentResult {
        budget.check(assignment.agent)
        budget.reserveModelCall(assignment.agent)

        val lease = if (assignment.scopePaths.isEmpty()) null else {
            workspaceCoordinator.acquire(
                agent = assignment.agent,
                taskId = assignment.taskId,
                paths = assignment.scopePaths,
                workspace = workspace,
            )
        }
        if (lease == null && assignment.scopePaths.isNotEmpty()) {
            val conflict = MadsWorkspaceConflict(
                path = assignment.scopePaths.first(),
                holder = MadsLeaseRef(assignment.agent, assignment.taskId),
                requester = MadsLeaseRef(assignment.agent, assignment.taskId),
                detail = "Workspace paths stayed busy; task was not started",
                detectedAtMs = System.currentTimeMillis(),
            )
            activity.emitConflict(conflict)
            activity.update(
                assignment.agent,
                MadsActivityStatus.FAILED,
                assignment.taskId,
                assignment.title,
                "Workspace conflict: ${conflict.path} is being edited by another agent",
            )
            return MadsAgentResult(
                agent = assignment.agent,
                taskId = assignment.taskId,
                status = MadsAgentResultStatus.FAILED,
                output = "Workspace conflict on ${conflict.path}. Another agent holds the file lease.",
                summaryForPm = "Workspace conflict: ${conflict.path} is owned by another active task",
                conflicts = listOf(conflict),
                revisionRound = assignment.revisionRound,
            )
        }

        activity.update(assignment.agent, MadsActivityStatus.RUNNING, assignment.taskId, assignment.title)
        val result = try {
            runtime.withAgentSlot(assignment.agent) {
                executor(assignment)
            }
        } catch (t: CancellationException) {
            activity.update(assignment.agent, MadsActivityStatus.CANCELLED, assignment.taskId, assignment.title, "Cancelled")
            throw t
        } catch (t: MadsBudgetExhausted) {
            activity.update(assignment.agent, MadsActivityStatus.FAILED, assignment.taskId, assignment.title, t.message)
            throw t
        } catch (t: Throwable) {
            val failed = MadsAgentResult(
                agent = assignment.agent,
                taskId = assignment.taskId,
                status = MadsAgentResultStatus.FAILED,
                output = t.message ?: t::class.simpleName.orEmpty(),
                summaryForPm = "Task ${assignment.taskId} failed before returning a result",
                revisionRound = assignment.revisionRound,
            )
            activity.update(assignment.agent, MadsActivityStatus.FAILED, assignment.taskId, assignment.title, failed.summaryForPm)
            activity.emitResultReturned(failed)
            workspaceCoordinator.releaseTask(assignment.taskId)
            return failed
        }

        result.usage?.let { usage ->
            budget.recordUsage(assignment.agent, usage)
        }
        val verified = workspaceCoordinator.verifyTask(assignment.taskId, workspace)
        workspaceCoordinator.releaseTask(assignment.taskId)

        val allConflicts = (result.conflicts + verified).distinctBy { it.path }
        val finalResult = if (allConflicts.isEmpty()) result else result.copy(
            status = if (result.status == MadsAgentResultStatus.COMPLETED) MadsAgentResultStatus.NEEDS_REVISION else result.status,
            conflicts = allConflicts,
            summaryForPm = result.summaryForPm + "\nWorkspace conflict: " +
                allConflicts.joinToString { it.path } + " changed during this task.",
        )
        activity.update(
            assignment.agent,
            when (finalResult.status) {
                MadsAgentResultStatus.FAILED -> MadsActivityStatus.FAILED
                MadsAgentResultStatus.CANCELLED -> MadsActivityStatus.CANCELLED
                else -> MadsActivityStatus.COMPLETED
            },
            assignment.taskId,
            assignment.title,
            finalResult.summaryForPm.take(240),
        )
        activity.emitResultReturned(finalResult)
        return finalResult
    }

    /** Runs independent assignments together, capped by the runtime gate. */
    suspend fun dispatchAll(
        assignments: List<MadsAssignment>,
        executor: suspend (MadsAssignment) -> MadsAgentResult,
    ): List<MadsAgentResult> = coroutineScope {
        assignments.map { assignment -> async { dispatch(assignment, executor) } }.awaitAll()
    }

    fun requestRevision(
        taskId: String,
        reason: String,
        requiredChanges: String,
        from: MadsAgentId = MadsAgentId.CODE_REVIEWER,
        target: MadsAgentId = MadsAgentId.DEVELOPER,
    ): MadsAgentMessage {
        budget.checkRevisionRound()
        val message = message(
            MadsAgentAction.RequestRevision(
                from = from,
                target = target,
                taskId = taskId,
                reason = reason,
                requiredChanges = requiredChanges,
            ),
        )
        budget.recordRevisionRound()
        return message
    }

    fun reportBudgetWarning(message: String) {
        activity.emitBudgetWarning(message)
    }
}
