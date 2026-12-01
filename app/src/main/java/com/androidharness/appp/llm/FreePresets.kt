package com.androidharness.appp.llm

import java.util.Locale

/**
 * A curated free provider. Each preset carries the quota mechanism the
 * provider actually uses, so the picker can group its models separately from
 * providers with a different allowance (hourly vs daily vs 5h/7d).
 */
data class FreePreset(
    val id: String,
    val label: String,
    val providerName: String,
    val baseUrl: String,
    val type: ProviderType = ProviderType.OPENAI_COMPAT,
    val anthropicBaseUrl: String? = null,
    val defaultModels: List<String>,
    val smallModel: String = "",
    val contextLength: Long = 128_000L,
    val requiresKey: Boolean = true,
    val isAutoRouter: Boolean = false,
    val isLocal: Boolean = false,
    /** True when the provider can be added without opening the key step (public, keyless endpoint). */
    val directAdd: Boolean = false,
    /** False for providers that mix paid models with :free variants (OpenRouter). */
    val freeAllModels: Boolean = true,
    val mechanism: QuotaMechanism = QuotaMechanism.NONE,
    val windowLabels: List<String> = emptyList(),
    val note: String = "",
    val hostMarkers: List<String> = emptyList(),
)

object FreePresets {

    val all: List<FreePreset> = listOf(
        FreePreset(
            id = "kilo-free",
            label = "Kilo Free",
            providerName = "Kilo Free",
            baseUrl = HarnessProvider.KILO_BASE_URL,
            defaultModels = listOf("kilo-auto/free"),
            requiresKey = false,
            mechanism = QuotaMechanism.HOURLY,
            windowLabels = listOf("1h"),
            note = HarnessProvider.KILO_NOTE,
            hostMarkers = listOf("api.kilo.ai"),
        ),
        FreePreset(
            id = "opencode-zen",
            label = "OpenCode Zen",
            providerName = "OpenCode Zen",
            baseUrl = HarnessProvider.BASE_URL,
            defaultModels = listOf("big-pickle", "glm-5-free", "minimax-m2.5-free", "qwen3-coder"),
            requiresKey = false,
            mechanism = QuotaMechanism.NONE,
            note = "Anonymous Zen relay; free tier has no published window",
            hostMarkers = listOf("opencode.ai"),
        ),
        FreePreset(
            id = "pollinations",
            label = "Pollinations",
            providerName = "Pollinations",
            baseUrl = "https://text.pollinations.ai/openai",
            defaultModels = listOf("openai-fast"),
            requiresKey = false,
            directAdd = true,
            mechanism = QuotaMechanism.PER_MINUTE,
            windowLabels = listOf("1m"),
            note = "~4 req/min per IP",
            hostMarkers = listOf("text.pollinations.ai"),
        ),
        FreePreset(
            id = "openrouter-free",
            label = "OpenRouter :free",
            providerName = "OpenRouter Free",
            baseUrl = "https://openrouter.ai/api/v1",
            defaultModels = listOf("qwen3-coder:free", "llama-3.3-70b-instruct:free", "deepseek-r1:free"),
            freeAllModels = false,
            mechanism = QuotaMechanism.DAILY,
            windowLabels = listOf("1d"),
            note = "Only the :free variants are covered by the daily allowance",
            hostMarkers = listOf("openrouter.ai"),
        ),
        FreePreset(
            id = "gemini-studio",
            label = "Gemini AI Studio",
            providerName = "Gemini AI Studio",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            type = ProviderType.GEMINI,
            defaultModels = listOf("gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.5-pro"),
            mechanism = QuotaMechanism.DAILY,
            windowLabels = listOf("1d"),
            note = "Free tier is rate-limited per minute and per day",
            hostMarkers = listOf("generativelanguage.googleapis.com"),
        ),
        FreePreset(
            id = "groq-free",
            label = "Groq Free",
            providerName = "Groq Free",
            baseUrl = "https://api.groq.com/openai/v1",
            defaultModels = listOf("llama-3.3-70b-versatile", "qwen-qwq-32b", "openai/gpt-oss-120b"),
            mechanism = QuotaMechanism.DAILY,
            windowLabels = listOf("1d"),
            note = "Free tier limits requests per minute and per day",
            hostMarkers = listOf("api.groq.com"),
        ),
        FreePreset(
            id = "nvidia-nim",
            label = "NVIDIA NIM",
            providerName = "NVIDIA NIM",
            baseUrl = "https://integrate.api.nvidia.com/v1",
            defaultModels = listOf(
                "qwen/qwen2.5-coder-32b-instruct",
                "deepseek-ai/deepseek-r1",
                "meta/llama-3.3-70b-instruct",
            ),
            mechanism = QuotaMechanism.CREDITS,
            note = "Free developer credits; no fixed reset window",
            hostMarkers = listOf("integrate.api.nvidia.com"),
        ),
        FreePreset(
            id = "cerebras-free",
            label = "Cerebras Free",
            providerName = "Cerebras Free",
            baseUrl = "https://api.cerebras.ai/v1",
            defaultModels = listOf("qwen-3-32b", "llama-3.3-70b", "qwen-3-235b-a22b-instruct-2507"),
            mechanism = QuotaMechanism.DAILY,
            windowLabels = listOf("1d"),
            note = "Free tier is capped by daily tokens",
            hostMarkers = listOf("api.cerebras.ai"),
        ),
        FreePreset(
            id = "github-models",
            label = "GitHub Models",
            providerName = "GitHub Models",
            baseUrl = "https://models.inference.ai.azure.com",
            defaultModels = listOf("gpt-4o", "gpt-4o-mini", "DeepSeek-R1"),
            mechanism = QuotaMechanism.DAILY,
            windowLabels = listOf("1d"),
            note = "Free with a GitHub account; request quota resets daily",
            hostMarkers = listOf("models.inference.ai.azure.com", "models.github.ai"),
        ),
        FreePreset(
            id = "mistral-free",
            label = "Mistral Free",
            providerName = "Mistral Free",
            baseUrl = "https://api.mistral.ai/v1",
            defaultModels = listOf("codestral-latest", "devstral-small-latest", "mistral-small-latest"),
            mechanism = QuotaMechanism.MONTHLY,
            windowLabels = listOf("30d"),
            note = "Free tier is a monthly allowance",
            hostMarkers = listOf("api.mistral.ai"),
        ),
        FreePreset(
            id = "ollama-local",
            label = "Ollama Local",
            providerName = "Ollama Local",
            baseUrl = "http://127.0.0.1:11434/v1",
            defaultModels = listOf("qwen2.5-coder:7b", "qwen3:8b", "deepseek-r1:8b"),
            requiresKey = false,
            isLocal = true,
            directAdd = true,
            mechanism = QuotaMechanism.UNLIMITED_LOCAL,
            windowLabels = listOf("local"),
            note = "Runs on-device; no plan limit",
            hostMarkers = listOf("127.0.0.1:11434", "localhost:11434"),
        ),
        FreePreset(
            id = "auto-free-router",
            label = "Auto Free Router",
            providerName = "Auto Free Router",
            baseUrl = "router://auto",
            defaultModels = listOf("auto-free"),
            requiresKey = false,
            isAutoRouter = true,
            directAdd = true,
            mechanism = QuotaMechanism.NONE,
            note = "Routes to the next free model when a group is exhausted",
            hostMarkers = listOf("router://auto"),
        ),
    )

    /** The preset a configured provider maps to, matched by its endpoint. */
    fun match(provider: ProviderConfig): FreePreset? {
        val base = provider.baseUrl.lowercase(Locale.ROOT)
        return all.firstOrNull { preset -> preset.hostMarkers.any { base.contains(it) } }
    }

    fun byId(id: String): FreePreset? = all.firstOrNull { it.id == id }

    /** The virtual picker entry whose run is resolved to a real free provider. */
    fun isAutoRouter(provider: ProviderConfig): Boolean =
        provider.baseUrl.trim().lowercase(Locale.ROOT).startsWith("router://") || match(provider)?.isAutoRouter == true

    /**
     * Free providers the auto router may use, tightest allowance first so a
     * per-minute or hourly window is spent before a daily or monthly one.
     * Only configured, enabled providers count; the router itself is skipped.
     */
    fun autoRoutes(providers: List<ProviderConfig>): List<ProviderConfig> =
        providers.asSequence()
            .filter { it.enabled && !isAutoRouter(it) }
            .mapNotNull { provider ->
                val preset = match(provider) ?: return@mapNotNull null
                val model = provider.model.ifBlank { preset.defaultModels.firstOrNull().orEmpty() }
                if (model.isBlank()) null else provider.copy(model = model) to rank(preset.mechanism)
            }
            .sortedBy { it.second }
            .map { it.first }
            .distinctBy { it.id }
            .toList()

    /** The rest of the chain as a fallback policy; null when nothing else can take over. */
    fun autoPolicy(routes: List<ProviderConfig>, primaryId: String): FallbackPolicy? {
        val rest = routes.filter { it.id != primaryId }.take(FallbackPolicy.MAX_TARGETS)
        if (rest.isEmpty()) return null
        return FallbackPolicy(
            enabled = true,
            targets = rest.map { FallbackTarget(it.id, it.model) },
            retries = 2,
        )
    }

    private fun rank(mechanism: QuotaMechanism): Int = when (mechanism) {
        QuotaMechanism.UNLIMITED_LOCAL -> 0
        QuotaMechanism.PER_MINUTE -> 1
        QuotaMechanism.HOURLY -> 2
        QuotaMechanism.DAILY -> 3
        QuotaMechanism.ROLLING_5H -> 4
        QuotaMechanism.WEEKLY_7D -> 5
        QuotaMechanism.MONTHLY -> 6
        QuotaMechanism.CREDITS -> 7
        QuotaMechanism.PER_KEY, QuotaMechanism.PER_MODEL -> 8
        QuotaMechanism.NONE -> 9
    }
}
