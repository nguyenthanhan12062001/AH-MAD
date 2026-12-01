package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.SubagentModelResolution
import com.androidharness.appp.agent.SubagentModels
import com.androidharness.appp.llm.ProviderConfig

/** Result of resolving a MADS model binding through existing provider/model data. */
sealed interface MadsModelResolution {
    data class Resolved(
        val binding: MadsModelBinding,
        val provider: ProviderConfig,
        val modelId: String,
        val source: MadsModelSource,
    ) : MadsModelResolution

    data class Unavailable(
        val requested: MadsModelBinding,
        val reason: String,
        /** PM must be told; no silent model switching. */
        val notifyPm: Boolean = true,
        val triedFallbacks: List<MadsModelFallback> = emptyList(),
    ) : MadsModelResolution
}

enum class MadsModelSource { REQUESTED, ACTIVE, PARENT, SUBAGENT, FALLBACK }

/**
 * Resolves optional MADS bindings using existing AndroidHarness provider data.
 * No provider id, endpoint or model name is hardcoded here.
 * If requested model is unavailable, uses configured fallback and reports to PM.
 */
object MadsModelResolver {

    fun resolve(
        binding: MadsModelBinding,
        availableProviders: List<ProviderConfig>,
        activeProvider: ProviderConfig?,
        parentProvider: ProviderConfig? = null,
        subagentProvider: ProviderConfig? = null,
        availableModelsByProvider: Map<String, List<String>> = emptyMap(),
    ): MadsModelResolution {
        val tried = mutableListOf<MadsModelFallback>()

        resolveRequested(binding, availableProviders, availableModelsByProvider)?.let { return it }

        if (binding.providerId != null || binding.modelId != null) {
            tried += binding.fallback
            fallbackProvider(binding.fallback, activeProvider, parentProvider, subagentProvider)?.let { provider ->
                resolveProvider(
                    provider = provider,
                    modelId = null,
                    requested = binding,
                    source = MadsModelSource.FALLBACK,
                    availableProviders = availableProviders,
                    availableModelsByProvider = availableModelsByProvider,
                )?.let { return it }
            }
            if (binding.fallback == MadsModelFallback.NONE) {
                return MadsModelResolution.Unavailable(
                    requested = binding,
                    reason = "Requested MADS model binding is unavailable and fallback is NONE",
                    triedFallbacks = tried,
                )
            }
        }

        // No explicit requested binding, or requested binding unavailable: inherit existing choice.
        val inherited = fallbackProvider(binding.fallback, activeProvider, parentProvider, subagentProvider)
            ?: activeProvider
        if (inherited != null) {
            resolveProvider(
                provider = inherited,
                modelId = null,
                requested = binding,
                source = sourceFor(binding.fallback),
                availableProviders = availableProviders,
                availableModelsByProvider = availableModelsByProvider,
            )?.let { return it }
        }

        return MadsModelResolution.Unavailable(
            requested = binding,
            reason = "No available provider/model found for MADS agent binding",
            triedFallbacks = tried,
        )
    }

    private fun resolveRequested(
        binding: MadsModelBinding,
        availableProviders: List<ProviderConfig>,
        availableModelsByProvider: Map<String, List<String>>,
    ): MadsModelResolution.Resolved? {
        if (binding.providerId == null && binding.modelId == null) return null
        val provider = binding.providerId?.let { id -> availableProviders.firstOrNull { it.id == id } } ?: return null
        return resolveProvider(
            provider = provider,
            modelId = binding.modelId,
            requested = binding,
            source = MadsModelSource.REQUESTED,
            availableProviders = availableProviders,
            availableModelsByProvider = availableModelsByProvider,
        )
    }

    private fun resolveProvider(
        provider: ProviderConfig,
        modelId: String?,
        requested: MadsModelBinding,
        source: MadsModelSource,
        availableProviders: List<ProviderConfig>,
        availableModelsByProvider: Map<String, List<String>>,
    ): MadsModelResolution.Resolved? {
        if (availableProviders.isNotEmpty() && availableProviders.none { it.id == provider.id }) return null
        val candidates = (availableModelsByProvider[provider.id].orEmpty() + provider.model).filter { it.isNotBlank() }.distinct()
        val requestedModel = modelId?.takeIf { it.isNotBlank() } ?: provider.model
        return when (val match = SubagentModels.match(requestedModel, candidates)) {
            is SubagentModelResolution.Resolved -> MadsModelResolution.Resolved(
                binding = MadsModelBinding(providerId = provider.id, modelId = match.modelId, fallback = requested.fallback),
                provider = provider.copy(model = match.modelId),
                modelId = match.modelId,
                source = source,
            )
            is SubagentModelResolution.Unknown -> null
            is SubagentModelResolution.Failed -> null
        }
    }

    private fun fallbackProvider(
        fallback: MadsModelFallback,
        activeProvider: ProviderConfig?,
        parentProvider: ProviderConfig?,
        subagentProvider: ProviderConfig?,
    ): ProviderConfig? = when (fallback) {
        MadsModelFallback.NONE -> null
        MadsModelFallback.FOLLOW_ACTIVE -> activeProvider
        MadsModelFallback.FOLLOW_PARENT -> parentProvider ?: activeProvider
        MadsModelFallback.FOLLOW_SUBAGENT -> subagentProvider ?: activeProvider
    }

    private fun sourceFor(fallback: MadsModelFallback): MadsModelSource = when (fallback) {
        MadsModelFallback.NONE -> MadsModelSource.REQUESTED
        MadsModelFallback.FOLLOW_ACTIVE -> MadsModelSource.ACTIVE
        MadsModelFallback.FOLLOW_PARENT -> MadsModelSource.PARENT
        MadsModelFallback.FOLLOW_SUBAGENT -> MadsModelSource.SUBAGENT
    }
}
