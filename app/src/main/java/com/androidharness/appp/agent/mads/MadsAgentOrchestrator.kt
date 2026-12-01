package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.PermissionMode
import com.androidharness.appp.agent.TaskBudget
import java.util.UUID

data class MadsAssignment(
    val id: String,
    val assignedBy: MadsAgentId,
    val agent: MadsAgentId,
    val taskId: String,
    val title: String,
    val instructions: String,
    val contextSummary: String = "",
    val permissionMode: PermissionMode,
    val agentMode: com.androidharness.appp.agent.AgentMode,
    val modelBinding: MadsModelBinding,
)

enum class MadsAgentResultStatus { COMPLETED, FAILED, PASS, FAIL, NEEDS_REVISION }

data class MadsAgentResult(
    val agent: MadsAgentId,
    val taskId: String,
    val status: MadsAgentResultStatus,
    val output: String,
    val summaryForPm: String = output.take(2000),
    val artifacts: List<String> = emptyList(),
    val revisionRound: Int = 0,
    /** Existing usage accounting; no separate MADS token ledger. */
    val usage: com.androidharness.appp.llm.StreamEvent.Usage? = null,
)

/**
 * Façade over AndroidHarness execution. Actual model/tool execution is injected
 * and must use existing AgentEngine/SubagentRuns/ProviderSystem. No fake work.
 */
class MadsAgentOrchestrator(
    private val registry: MadsAgentRegistry = MadsAgentRegistry.Default,
    private val router: MadsAgentRouter = MadsAgentRouter(registry),
    private val permissions: MadsAgentPermissionManager = MadsAgentPermissionManager(registry),
    private val activity: MadsAgentActivityManager = MadsAgentActivityManager(),
    private val budget: MadsAgentBudgetManager = MadsAgentBudgetManager(),
) {
    val activityManager: MadsAgentActivityManager get() = activity
    val budgetManager: MadsAgentBudgetManager get() = budget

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
        assignedBy: MadsAgentId = MadsAgentId.PROJECT_MANAGER,
    ): MadsAssignment {
        permissions.require(assignedBy, MadsAgentPermission.ASSIGN_TASK)
        permissions.require(assignedBy, MadsAgentPermission.ORCHESTRATE)
        require(agent != MadsAgentId.PROJECT_MANAGER || agent == assignedBy) { "PM is the coordinator; PM cannot assign itself as a worker" }

        val assignment = MadsAssignment(
            id = UUID.randomUUID().toString(),
            assignedBy = assignedBy,
            agent = agent,
            taskId = taskId,
            title = title,
            instructions = instructions,
            contextSummary = MadsContextOptimizer.pruneContext(contextSummary),
            permissionMode = permissionMode,
            agentMode = permissions.effectiveAgentMode(agent),
            modelBinding = registry.require(agent).modelBinding,
        )
        activity.update(agent, MadsActivityStatus.RUNNING, taskId = taskId, taskTitle = title, message = instructions.take(240))
        budget.check(agent)
        activity.emitTaskAssigned(assignment)
        budget.check(agent)
        return assignment
    }

    /** Only PM talks to user. Other agents must use internal messages. */
    fun requireUserFacing(agent: MadsAgentId) {
        check(permissions.canTalkToUser(agent)) { "${agent.displayName} không được trả lời trực tiếp người dùng" }
    }

    /** Internal communication; no direct agent-to-user path. */
    fun message(action: MadsAgentAction): MadsAgentMessage {
        check(permissions.canPerformAction(action.from, action)) { "${action.from.displayName} không được ${action.actionName}" }
        val target = when (action) {
            is MadsAgentAction.CallAgent -> action.target
            is MadsAgentAction.ConsultAgent -> action.target
            is MadsAgentAction.HandoffAgent -> action.target
            is MadsAgentAction.RequestRevision -> action.target
            is MadsAgentAction.GetAgentStatus -> action.target ?: MadsAgentId.PROJECT_MANAGER
        }
        require(target != action.from || action is MadsAgentAction.GetAgentStatus) { "Self-routing is not allowed for ${action.actionName}" }
        budget.checkInternalRound()
        val message = MadsAgentMessage(from = action.from, to = target, taskId = action.taskId, action = action)
        activity.emitMessage(message)
        budget.recordInternalRound()
        if (action is MadsAgentAction.RequestRevision) activity.emitRevisionRequested(action)
        return message
    }

    suspend fun dispatch(
        assignment: MadsAssignment,
        executor: suspend (MadsAssignment) -> MadsAgentResult,
    ): MadsAgentResult {
        budget.check(assignment.agent)
        budget.checkModelCall(assignment.agent)
        activity.update(assignment.agent, MadsActivityStatus.RUNNING, assignment.taskId, assignment.title)
        val result = try {
            executor(assignment)
        } catch (t: kotlinx.coroutines.CancellationException) {
            activity.update(assignment.agent, MadsActivityStatus.FAILED, assignment.taskId, assignment.title, t.message)
            throw t
        } catch (t: Throwable) {
            activity.update(assignment.agent, MadsActivityStatus.FAILED, assignment.taskId, assignment.title, t.message)
            throw t
        }
        budget.recordModelCall(assignment.agent)
        result.usage?.let { usage ->
            budget.recordUsage(assignment.agent, usage)
        }
        budget.check(assignment.agent)
        activity.update(
            assignment.agent,
            if (result.status == MadsAgentResultStatus.FAILED) MadsActivityStatus.FAILED else MadsActivityStatus.COMPLETED,
            assignment.taskId,
            assignment.title,
            result.summaryForPm.take(240),
        )
        activity.emitResultReturned(result)
        return result
    }

    fun requestRevision(
        taskId: String,
        reason: String,
        requiredChanges: String,
        from: MadsAgentId = MadsAgentId.CODE_REVIEWER,
        target: MadsAgentId = MadsAgentId.DEVELOPER,
    ): MadsAgentMessage {
        budget.checkRevisionRound()
        val result = message(MadsAgentAction.RequestRevision(from = from, target = target, taskId = taskId, reason = reason, requiredChanges = requiredChanges))
        budget.recordRevisionRound()
        return result
    }
}

/**
 * AH-MADS Phase 6 token manager.
 *
 * Total token counting stays in existing TaskBudget. We do NOT keep a second
 * total ledger. We only keep per-agent attribution + model-call/round counters
 * required by MadsTokenBudgetSettings.
 */
class MadsAgentBudgetManager(
    private val taskBudget: TaskBudget? = null,
    private var madsSettings: MadsTokenBudgetSettings = MadsTokenBudgetSettings(),
) {
    private val perAgent = mutableMapOf<MadsAgentId, MadsAgentTokenUsage>()
    private val modelCallsByAgent = mutableMapOf<MadsAgentId, Int>()
    private var modelCallsTotal: Int = 0
    private var internalRounds: Int = 0
    private var revisionRounds: Int = 0

    @Synchronized fun setTokenBudget(settings: MadsTokenBudgetSettings) { madsSettings = settings }

    @Synchronized fun check(agent: MadsAgentId? = null) {
        taskBudget?.check()
        val limits = madsSettings
        val used = usedTokens()
        if (limits.totalTaskMaxTokens > 0 && used >= limits.totalTaskMaxTokens) {
            throw MadsBudgetExhausted(MadsBudgetLimit.TOTAL_TASK_TOKENS, "MADS total task token limit reached", used, limits.totalTaskMaxTokens)
        }
        if (agent != null && limits.perAgentMaxTokens > 0) {
            val agentUsed = perAgent[agent]?.total ?: 0L
            if (agentUsed >= limits.perAgentMaxTokens) {
                throw MadsBudgetExhausted(MadsBudgetLimit.PER_AGENT_TOKENS, "MADS per-agent token limit reached for ${agent.displayName}", agentUsed, limits.perAgentMaxTokens)
            }
        }
    }

    @Synchronized fun checkModelCall(agent: MadsAgentId) {
        check(agent)
        val max = madsSettings.maxModelCalls
        if (max > 0 && modelCallsTotal + 1 > max) {
            throw MadsBudgetExhausted(MadsBudgetLimit.MAX_MODEL_CALLS, "MADS max model calls reached", modelCallsTotal.toLong(), max.toLong())
        }
    }

    @Synchronized fun recordModelCall(agent: MadsAgentId) {
        checkModelCall(agent)
        modelCallsTotal++
        modelCallsByAgent[agent] = (modelCallsByAgent[agent] ?: 0) + 1
    }

    @Synchronized fun checkInternalRound() {
        check()
        val max = madsSettings.maxInternalRounds
        if (max > 0 && internalRounds + 1 > max) {
            throw MadsBudgetExhausted(MadsBudgetLimit.MAX_INTERNAL_ROUNDS, "MADS max internal rounds reached", internalRounds.toLong(), max.toLong())
        }
    }

    @Synchronized fun recordInternalRound() {
        checkInternalRound()
        internalRounds++
    }

    @Synchronized fun checkRevisionRound() {
        check()
        val max = madsSettings.maxRevisionRounds
        if (max > 0 && revisionRounds + 1 > max) {
            throw MadsBudgetExhausted(MadsBudgetLimit.MAX_REVISION_ROUNDS, "MADS max revision rounds reached", revisionRounds.toLong(), max.toLong())
        }
    }

    @Synchronized fun recordRevisionRound() {
        checkRevisionRound()
        revisionRounds++
    }

    /** Adds usage once to existing TaskBudget and once to per-agent attribution; total is not double counted. */
    @Synchronized fun recordUsage(
        agent: MadsAgentId,
        usage: com.androidharness.appp.llm.StreamEvent.Usage,
        dollars: Double? = null,
        estimated: Boolean = false,
    ): MadsAgentTokenUsage {
        taskBudget?.add(usage.inputTokens, usage.outputTokens, dollars)
        val current = perAgent[agent] ?: MadsAgentTokenUsage()
        val updated = current.copy(
            inputTokens = current.inputTokens + usage.inputTokens,
            outputTokens = current.outputTokens + usage.outputTokens,
            cachedInputTokens = current.cachedInputTokens + usage.cachedInputTokens,
            cacheWriteTokens = current.cacheWriteTokens + usage.cacheWriteTokens,
            estimated = current.estimated || estimated,
        )
        perAgent[agent] = updated
        return updated
    }

    /** Backward-compatible raw add; still existing TaskBudget only. */
    fun add(inputTokens: Int, outputTokens: Int, dollars: Double? = null, agent: MadsAgentId? = null) {
        taskBudget?.add(inputTokens, outputTokens, dollars)
        if (agent != null) {
            val current = perAgent[agent] ?: MadsAgentTokenUsage()
            perAgent[agent] = current.copy(
                inputTokens = current.inputTokens + inputTokens,
                outputTokens = current.outputTokens + outputTokens,
            )
        }
    }

    fun usage(): MadsBudgetUsage? = taskBudget?.usage()?.let { MadsBudgetUsage(it.first, it.second, it.third) }

    @Synchronized fun usedTokens(): Long =
        taskBudget?.usage()?.first ?: perAgent.values.sumOf { it.total }

    @Synchronized fun snapshot(): MadsBudgetSnapshot {
        val base = usage()
        val used = usedTokens()
        val maxTotal = madsSettings.totalTaskMaxTokens
        return MadsBudgetSnapshot(
            usedTokens = used,
            totalTaskMaxTokens = maxTotal,
            remainingTokens = if (maxTotal > 0) (maxTotal - used).coerceAtLeast(0) else null,
            perAgent = perAgent.toMap(),
            modelCallsTotal = modelCallsTotal,
            modelCallsByAgent = modelCallsByAgent.toMap(),
            maxModelCalls = madsSettings.maxModelCalls,
            remainingModelCalls = if (madsSettings.maxModelCalls > 0) (madsSettings.maxModelCalls - modelCallsTotal).coerceAtLeast(0) else null,
            internalRounds = internalRounds,
            maxInternalRounds = madsSettings.maxInternalRounds,
            revisionRounds = revisionRounds,
            maxRevisionRounds = madsSettings.maxRevisionRounds,
            cost = base?.cost ?: 0.0,
            elapsedMs = base?.elapsedMs ?: 0L,
            tokenBudget = madsSettings,
        )
    }
}

data class MadsBudgetUsage(val tokens: Long, val cost: Double, val elapsedMs: Long)

data class MadsAgentTokenUsage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cachedInputTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val estimated: Boolean = false,
) { val total: Long get() = inputTokens + outputTokens }

data class MadsBudgetSnapshot(
    val usedTokens: Long,
    val totalTaskMaxTokens: Long,
    val remainingTokens: Long?,
    val perAgent: Map<MadsAgentId, MadsAgentTokenUsage>,
    val modelCallsTotal: Int,
    val modelCallsByAgent: Map<MadsAgentId, Int>,
    val maxModelCalls: Int,
    val remainingModelCalls: Int?,
    val internalRounds: Int,
    val maxInternalRounds: Int,
    val revisionRounds: Int,
    val maxRevisionRounds: Int,
    val cost: Double,
    val elapsedMs: Long,
    val tokenBudget: MadsTokenBudgetSettings,
)

enum class MadsBudgetLimit { TOTAL_TASK_TOKENS, PER_AGENT_TOKENS, MAX_MODEL_CALLS, MAX_INTERNAL_ROUNDS, MAX_REVISION_ROUNDS, EXISTING_TASK_BUDGET }

class MadsBudgetExhausted(
    val limit: MadsBudgetLimit,
    message: String,
    val used: Long,
    val max: Long,
) : kotlinx.coroutines.CancellationException(message)

