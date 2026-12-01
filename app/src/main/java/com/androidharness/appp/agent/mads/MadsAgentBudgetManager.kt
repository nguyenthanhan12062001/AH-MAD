package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.TaskBudget

/**
 * Token accounting for AH-MADS.
 *
 * The total token/cost/time counter stays in the existing AndroidHarness
 * [TaskBudget]; this class never keeps a second total ledger. It only adds the
 * per-agent attribution and the call/round counters required by the MADS
 * budget settings, and it throws a real (non-cancellation) error so PM can stop
 * the workflow and still answer the user.
 */
class MadsAgentBudgetManager(
    private val taskBudget: TaskBudget? = null,
    settings: MadsTokenBudgetSettings = MadsTokenBudgetSettings(),
) {
    private var madsSettings: MadsTokenBudgetSettings = settings.effective()
    private val perAgent = mutableMapOf<MadsAgentId, MadsAgentTokenUsage>()
    private val modelCallsByAgent = mutableMapOf<MadsAgentId, Int>()
    private var modelCallsTotal = 0
    private var internalRounds = 0
    private var revisionRounds = 0
    private var lastCost = 0.0

    @Synchronized
    fun setTokenBudget(settings: MadsTokenBudgetSettings) {
        madsSettings = settings.effective()
    }

    @Synchronized
    fun limits(): MadsTokenBudgetSettings = madsSettings

    @Synchronized
    fun check(agent: MadsAgentId? = null) {
        taskBudget?.check()
        val limits = madsSettings
        val used = usedTokens()
        if (limits.totalTaskMaxTokens > 0 && used >= limits.totalTaskMaxTokens) {
            throw MadsBudgetExhausted(
                MadsBudgetLimit.TOTAL_TASK_TOKENS,
                "MADS total task token limit reached",
                used,
                limits.totalTaskMaxTokens,
            )
        }
        if (agent != null && limits.perAgentMaxTokens > 0) {
            val agentUsed = perAgent[agent]?.total ?: 0L
            if (agentUsed >= limits.perAgentMaxTokens) {
                throw MadsBudgetExhausted(
                    MadsBudgetLimit.PER_AGENT_TOKENS,
                    "MADS per-agent token limit reached for ${agent.displayName}",
                    agentUsed,
                    limits.perAgentMaxTokens,
                )
            }
        }
    }

    /**
     * Atomically reserves one model call for [agent].
     *
     * Check and increment must be one operation: dispatchAll starts several
     * assignments in parallel, so a separate check followed by a later
     * recordModelCall lets every concurrent task pass the same limit.
     */
    @Synchronized
    fun reserveModelCall(agent: MadsAgentId) {
        check(agent)
        val max = madsSettings.maxModelCalls
        if (max > 0 && modelCallsTotal + 1 > max) {
            throw MadsBudgetExhausted(
                MadsBudgetLimit.MAX_MODEL_CALLS,
                "MADS max model calls reached",
                modelCallsTotal.toLong(),
                max.toLong(),
            )
        }
        modelCallsTotal++
        modelCallsByAgent[agent] = (modelCallsByAgent[agent] ?: 0) + 1
    }

    @Synchronized
    fun checkInternalRound() {
        check()
        val max = madsSettings.maxInternalRounds
        if (max > 0 && internalRounds + 1 > max) {
            throw MadsBudgetExhausted(
                MadsBudgetLimit.MAX_INTERNAL_ROUNDS,
                "MADS max internal rounds reached",
                internalRounds.toLong(),
                max.toLong(),
            )
        }
    }

    @Synchronized
    fun recordInternalRound() {
        internalRounds++
    }

    @Synchronized
    fun checkRevisionRound() {
        check()
        val max = madsSettings.maxRevisionRounds
        if (max > 0 && revisionRounds + 1 > max) {
            throw MadsBudgetExhausted(
                MadsBudgetLimit.MAX_REVISION_ROUNDS,
                "MADS max revision rounds reached",
                revisionRounds.toLong(),
                max.toLong(),
            )
        }
    }

    @Synchronized
    fun recordRevisionRound() {
        revisionRounds++
    }

    /** Adds usage once to the shared TaskBudget and once to per-agent attribution. */
    @Synchronized
    fun recordUsage(
        agent: MadsAgentId,
        usage: com.androidharness.appp.llm.StreamEvent.Usage,
        dollars: Double? = null,
        estimated: Boolean = false,
    ): MadsAgentTokenUsage {
        taskBudget?.add(usage.inputTokens, usage.outputTokens, dollars)
        if (dollars != null) lastCost += dollars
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

    @Synchronized
    fun usedTokens(): Long = taskBudget?.usage()?.first ?: perAgent.values.sumOf { it.total }

    @Synchronized
    fun remainingTokens(): Long? {
        val max = madsSettings.totalTaskMaxTokens
        return if (max > 0) (max - usedTokens()).coerceAtLeast(0) else null
    }

    /** PM asks before assigning more work. */
    @Synchronized
    fun canAfford(agent: MadsAgentId, estimatedTokens: Long = 1_000): Boolean {
        if (remainingTokens()?.let { it < estimatedTokens } == true) return false
        val perAgentMax = madsSettings.perAgentMaxTokens
        if (perAgentMax > 0) {
            val used = perAgent[agent]?.total ?: 0L
            if (used + estimatedTokens > perAgentMax) return false
        }
        val maxCalls = madsSettings.maxModelCalls
        if (maxCalls > 0 && modelCallsTotal >= maxCalls) return false
        return true
    }

    @Synchronized
    fun snapshot(): MadsBudgetSnapshot {
        val usage = taskBudget?.usage()
        return MadsBudgetSnapshot(
            usedTokens = usedTokens(),
            totalTaskMaxTokens = madsSettings.totalTaskMaxTokens,
            remainingTokens = remainingTokens(),
            perAgent = perAgent.toMap(),
            modelCallsTotal = modelCallsTotal,
            modelCallsByAgent = modelCallsByAgent.toMap(),
            maxModelCalls = madsSettings.maxModelCalls,
            remainingModelCalls = if (madsSettings.maxModelCalls > 0) {
                (madsSettings.maxModelCalls - modelCallsTotal).coerceAtLeast(0)
            } else null,
            internalRounds = internalRounds,
            maxInternalRounds = madsSettings.maxInternalRounds,
            revisionRounds = revisionRounds,
            maxRevisionRounds = madsSettings.maxRevisionRounds,
            cost = usage?.second ?: lastCost,
            elapsedMs = usage?.third ?: 0L,
            tokenBudget = madsSettings,
        )
    }
}

data class MadsAgentTokenUsage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cachedInputTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val estimated: Boolean = false,
) {
    val total: Long get() = inputTokens + outputTokens
}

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
) {
    fun summary(): String = buildString {
        append("tokens=$usedTokens")
        remainingTokens?.let { append("/$it left") }
        append(" · calls=$modelCallsTotal")
        append(" · rounds=$internalRounds · revisions=$revisionRounds")
    }
}

enum class MadsBudgetLimit {
    TOTAL_TASK_TOKENS,
    PER_AGENT_TOKENS,
    MAX_MODEL_CALLS,
    MAX_INTERNAL_ROUNDS,
    MAX_REVISION_ROUNDS,
    EXISTING_TASK_BUDGET,
}

/** A normal error (not a CancellationException) so PM can report it to the user. */
class MadsBudgetExhausted(
    val limit: MadsBudgetLimit,
    message: String,
    val used: Long,
    val max: Long,
) : RuntimeException(message)
