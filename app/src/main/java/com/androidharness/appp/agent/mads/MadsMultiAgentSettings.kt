package com.androidharness.appp.agent.mads

/** Persisted via existing SettingsRepository/DataStore. No model/provider endpoint hardcoding. */
@kotlinx.serialization.Serializable
data class MadsMultiAgentSettings(
    /** Keys are MadsAgentId.name. Missing key = follow existing AndroidHarness selection. */
    val models: Map<String, MadsModelBinding> = emptyMap(),
    val tokenBudget: MadsTokenBudgetSettings = MadsTokenBudgetSettings(),
) {
    fun bindingFor(agent: MadsAgentId): MadsModelBinding =
        models[agent.name] ?: MadsModelBinding(fallback = MadsModelFallback.FOLLOW_ACTIVE)
}

@kotlinx.serialization.Serializable
enum class MadsTokenBudgetMode { AUTO, LOW, BALANCED, HIGH, CUSTOM }

@kotlinx.serialization.Serializable
data class MadsTokenBudgetSettings(
    val mode: MadsTokenBudgetMode = MadsTokenBudgetMode.AUTO,
    /** 0 = no explicit extra MADS limit; still respects existing TaskBudget. */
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
}
