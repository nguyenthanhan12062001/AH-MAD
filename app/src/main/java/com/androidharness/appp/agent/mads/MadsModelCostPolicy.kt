package com.androidharness.appp.agent.mads

import com.androidharness.appp.llm.ModelPrices
import com.androidharness.appp.llm.ProviderConfig

/**
 * Prefer cheaper/free suitable models when PM must choose between providers.
 * No model or provider is hardcoded; prices come from the existing ModelPrices
 * table and unknown models rank last only by cost, never by name.
 */
object MadsModelCostPolicy {

    fun estimatedCostPerMillionTokens(config: ProviderConfig): Double =
        ModelPrices.estimate(
            model = config.model,
            totalInputTokens = 1_000_000,
            outputTokens = 0,
            providerKey = config.id,
        ) ?: Double.MAX_VALUE

    fun preferCheaper(models: List<ProviderConfig>): List<ProviderConfig> =
        models.sortedWith(
            compareBy<ProviderConfig> { estimatedCostPerMillionTokens(it) }
                .thenBy { it.model.lowercase() },
        )

    fun cheapestFirst(
        models: List<ProviderConfig>,
        capabilityFilter: (ProviderConfig) -> Boolean = { true },
    ): List<ProviderConfig> = preferCheaper(models.filter(capabilityFilter))

    /** True when the model is free (no listed price) or cheaper than [other]. */
    fun isCheaperOrFree(candidate: ProviderConfig, other: ProviderConfig): Boolean =
        estimatedCostPerMillionTokens(candidate) <= estimatedCostPerMillionTokens(other)
}
