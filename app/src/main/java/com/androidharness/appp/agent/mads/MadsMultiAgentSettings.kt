package com.androidharness.appp.agent.mads

import kotlinx.serialization.Serializable

/**
 * Persisted in the existing SettingsRepository/DataStore under one key.
 * No provider id, endpoint or model name is hardcoded here; bindings are
 * resolved through ProviderRepository/ModelCatalog at run time.
 */
@Serializable
data class MadsMultiAgentSettings(
    /** AH-MADS orchestration on/off. Off restores the original single-agent run. */
    val enabled: Boolean = true,
    /** Keyed by [MadsAgentId.name]. Missing key = enabled with inherited model. */
    val agents: Map<String, MadsAgentConfig> = emptyMap(),
    val tokenBudget: MadsTokenBudgetSettings = MadsTokenBudgetSettings(),
    /** Hard cap on agents executing at the same time (queue keeps the rest). */
    val maxConcurrentAgents: Int = 2,
    val resourceMode: MadsResourceMode = MadsResourceMode.BALANCED,
) {
    fun configFor(agent: MadsAgentId): MadsAgentConfig = agents[agent.name] ?: MadsAgentConfig()

    fun bindingFor(agent: MadsAgentId): MadsModelBinding = configFor(agent).binding

    fun isEnabled(agent: MadsAgentId): Boolean = enabled && configFor(agent).enabled

    fun enabledAgents(): List<MadsAgentId> = MadsAgentId.all.filter(::isEnabled)

    fun withAgent(agent: MadsAgentId, config: MadsAgentConfig): MadsMultiAgentSettings =
        copy(agents = agents + (agent.name to config))

    fun withBinding(agent: MadsAgentId, binding: MadsModelBinding): MadsMultiAgentSettings =
        withAgent(agent, configFor(agent).copy(binding = binding))

    /** Effective concurrency: resource mode caps the user setting. */
    val effectiveConcurrency: Int
        get() = maxConcurrentAgents.coerceIn(1, resourceMode.maxConcurrency)

    companion object {
        val Default = MadsMultiAgentSettings()
    }
}

@Serializable
enum class MadsResourceMode(val maxConcurrency: Int) {
    /** One agent at a time; lowest memory and token pressure. */
    LOW_POWER(1),
    /** Two agents; default balance between latency and cost. */
    BALANCED(2),
    /** Up to three agents for large, independent tasks. */
    HIGH_THROUGHPUT(3),
    /** Follow the user's concurrency setting (capped at the five agents). */
    UNLIMITED(5),
}

@Serializable
enum class MadsTokenBudgetMode { AUTO, LOW, BALANCED, HIGH, CUSTOM }

/**
 * Budget limits. Zero means "no explicit extra MADS limit"; the existing
 * AndroidHarness TaskBudget still applies. [MadsTokenBudgetMode] presets only
 * fill the limits when the user keeps CUSTOM values at zero.
 */
@Serializable
data class MadsTokenBudgetSettings(
    val mode: MadsTokenBudgetMode = MadsTokenBudgetMode.AUTO,
    val totalTaskMaxTokens: Long = 0L,
    val perAgentMaxTokens: Long = 0L,
    val maxModelCalls: Int = 0,
    val maxInternalRounds: Int = 0,
    val maxRevisionRounds: Int = 0,
) {
    init {
        require(totalTaskMaxTokens >= 0) { "totalTaskMaxTokens >= 0" }
        require(perAgentMaxTokens >= 0) { "perAgentMaxTokens >= 0" }
        require(maxModelCalls >= 0) { "maxModelCalls >= 0" }
        require(maxInternalRounds >= 0) { "maxInternalRounds >= 0" }
        require(maxRevisionRounds >= 0) { "maxRevisionRounds >= 0" }
    }

    /** Limits actually enforced for [mode]; CUSTOM uses the stored values as-is. */
    fun effective(): MadsTokenBudgetSettings = when (mode) {
        MadsTokenBudgetMode.AUTO -> this
        MadsTokenBudgetMode.LOW -> copy(totalTaskMaxTokens = 40_000, perAgentMaxTokens = 12_000, maxModelCalls = 4, maxInternalRounds = 6, maxRevisionRounds = 1)
        MadsTokenBudgetMode.BALANCED -> copy(totalTaskMaxTokens = 120_000, perAgentMaxTokens = 40_000, maxModelCalls = 10, maxInternalRounds = 16, maxRevisionRounds = 2)
        MadsTokenBudgetMode.HIGH -> copy(totalTaskMaxTokens = 400_000, perAgentMaxTokens = 120_000, maxModelCalls = 24, maxInternalRounds = 40, maxRevisionRounds = 3)
        MadsTokenBudgetMode.CUSTOM -> this
    }

    /** How many helper agents a run may use under this mode. */
    fun helperLimit(): Int = when (mode) {
        MadsTokenBudgetMode.LOW -> 2
        MadsTokenBudgetMode.BALANCED -> 3
        MadsTokenBudgetMode.HIGH -> 4
        MadsTokenBudgetMode.CUSTOM -> MadsAgentId.workers.size
        MadsTokenBudgetMode.AUTO -> MadsAgentId.workers.size
    }
}
