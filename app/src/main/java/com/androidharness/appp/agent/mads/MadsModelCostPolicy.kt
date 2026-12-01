package com.androidharness.appp.agent.mads

import com.androidharness.appp.llm.ModelPrices
import com.androidharness.appp.llm.ProviderConfig

/** Phase 6 prefer cheap/free suitable models. No model/provider hardcoding. */
object MadsModelCostPolicy {
    fun estimatedCostPerMillionTokens(config: ProviderConfig): Double =
        ModelPrices.estimate(
            model = config.model,
            totalInputTokens = 1_000_000,
            outputTokens = 0,
            providerKey = config.id,
        ) ?: 0.0

    fun preferCheaperFree(models: List<ProviderConfig>): List<ProviderConfig> =
        models.sortedWith(
            compareBy<ProviderConfig> { estimatedCostPerMillionTokens(it) }
                .thenBy { it.model.lowercase() },
        )

    fun cheapestFreeFirst(models: List<ProviderConfig>, capabilityFilter: (ProviderConfig) -> Boolean = { true }): List<ProviderConfig> =
        preferCheaperFree(models.filter(capabilityFilter))
}
