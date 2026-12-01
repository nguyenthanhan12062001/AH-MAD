package com.androidharness.appp.llm

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import kotlin.math.roundToInt

/**
 * One plan-limit window shown for a quota group. [remaining] is null when the
 * provider has not reported a live figure yet; the label still names the
 * window ("5h", "7d", "1h"), so the picker can show the recovery horizon.
 */
data class QuotaWindow(
    val label: String,
    val remaining: Float? = null,
    val resetIso: String? = null,
    val countdown: String? = null,
    val oneDecimal: Boolean = false,
)

/**
 * One quota mechanism. Groups are never merged across mechanisms: a provider
 * that pools an hourly allowance and a per-minute allowance shows two
 * separate groups, each with its own windows.
 */
enum class QuotaMechanism {
    ROLLING_5H, WEEKLY_7D, DAILY, HOURLY, MONTHLY, PER_MINUTE, PER_KEY, PER_MODEL, CREDITS, UNLIMITED_LOCAL, NONE
}

/**
 * Models sharing one plan limit. [modelIds] empty means every free model of
 * the provider; a non-empty set pins the group to those ids (for example the
 * per-minute Pollinations entry inside the Harness pool).
 */
data class QuotaGroup(
    val id: String,
    val title: String,
    val providerId: String,
    val mechanism: QuotaMechanism,
    val windows: List<QuotaWindow> = emptyList(),
    val description: String = "",
    val modelIds: Set<String> = emptySet(),
) {
    val hasWindows: Boolean get() = windows.isNotEmpty()
}

object QuotaGroups {
    private val TIER_SUFFIX = Regex("-(extra-low|low|medium|med|high)$", RegexOption.IGNORE_CASE)

    /** All tiers of one model share a quota, so the tier suffix is dropped from the key. */
    fun modelKey(modelId: String): String = modelId.replace(TIER_SUFFIX, "").trim().lowercase(Locale.ROOT)

    fun defaultWindowLabels(mechanism: QuotaMechanism): List<String> = when (mechanism) {
        QuotaMechanism.PER_MINUTE -> listOf("1m")
        QuotaMechanism.HOURLY -> listOf("1h")
        QuotaMechanism.ROLLING_5H -> listOf("5h")
        QuotaMechanism.DAILY -> listOf("1d")
        QuotaMechanism.WEEKLY_7D -> listOf("7d")
        QuotaMechanism.MONTHLY -> listOf("30d")
        else -> emptyList()
    }

    fun mechanismLabel(mechanism: QuotaMechanism): String = when (mechanism) {
        QuotaMechanism.PER_MINUTE -> "per minute"
        QuotaMechanism.HOURLY -> "hourly"
        QuotaMechanism.ROLLING_5H -> "5h rolling"
        QuotaMechanism.DAILY -> "daily"
        QuotaMechanism.WEEKLY_7D -> "7d weekly"
        QuotaMechanism.MONTHLY -> "monthly"
        QuotaMechanism.PER_KEY -> "per key"
        QuotaMechanism.PER_MODEL -> "per model"
        QuotaMechanism.CREDITS -> "credits"
        QuotaMechanism.UNLIMITED_LOCAL -> "local"
        QuotaMechanism.NONE -> "free"
    }

    /**
     * Groups declared for a provider. Harness is special: its pool mixes the
     * Kilo hourly allowance with Pollinations' per-minute allowance, so it
     * returns one group per upstream instead of one shared bar.
     */
    fun forProvider(provider: ProviderConfig): List<QuotaGroup> {
        if (provider.id == HarnessProvider.ID) return listOf(
            QuotaGroup(
                id = "harness-kilo",
                title = "Kilo free",
                providerId = provider.id,
                mechanism = QuotaMechanism.HOURLY,
                windows = listOf(QuotaWindow("1h")),
                description = HarnessProvider.KILO_NOTE,
            ),
            QuotaGroup(
                id = "harness-pollinations",
                title = "Pollinations",
                providerId = provider.id,
                mechanism = QuotaMechanism.PER_MINUTE,
                windows = listOf(QuotaWindow("1m")),
                description = "Pollinations · ~4 req/min per IP",
                modelIds = setOf("openai-fast"),
            ),
        )
        val preset = FreePresets.match(provider) ?: return emptyList()
        val labels = preset.windowLabels.ifEmpty { defaultWindowLabels(preset.mechanism) }
        return listOf(
            QuotaGroup(
                id = preset.id,
                title = preset.label,
                providerId = provider.id,
                mechanism = preset.mechanism,
                windows = labels.map { QuotaWindow(it) },
                description = preset.note,
            )
        )
    }

    /** The group a model belongs to: user override first, then a pinned group, then the provider-wide free group. */
    fun groupOf(
        provider: ProviderConfig,
        model: ModelEntry,
        groups: List<QuotaGroup>,
        overrides: Map<String, String>,
    ): QuotaGroup? {
        if (groups.isEmpty()) return null
        overrides[QuotaGroupPrefs.key(provider.id, modelKey(model.id))]?.let { id ->
            groups.firstOrNull { it.id == id }?.let { return it }
        }
        groups.firstOrNull { model.id in it.modelIds }?.let { return it }
        val general = groups.firstOrNull { it.modelIds.isEmpty() } ?: return null
        return general.takeIf { isFree(provider, model) }
    }

    /** True for models the free presets expose without a paid plan. */
    fun isFree(provider: ProviderConfig, model: ModelEntry): Boolean {
        if (model.isFree) return true
        if (provider.id == HarnessProvider.ID) return true
        if (com.androidharness.appp.local.LocalModelCatalog.isLocal(provider.id)) return true
        val preset = FreePresets.match(provider) ?: return false
        return preset.freeAllModels || model.id.endsWith(":free", ignoreCase = true) ||
            preset.defaultModels.any { it.equals(model.id, ignoreCase = true) }
    }

    /** A failure told us when this group's window renews; the picker shows the countdown. */
    fun withLiveReset(group: QuotaGroup, resetIso: String?): QuotaGroup {
        if (resetIso == null || group.windows.isEmpty()) return group
        return group.copy(windows = group.windows.mapIndexed { index, window ->
            if (index == 0 && window.resetIso == null) window.copy(resetIso = resetIso) else window
        })
    }

    /** "5h 48.8% · reset 2h 13m"; without live data it names the recovery window ("1h window"). */
    fun windowText(window: QuotaWindow, now: Long = System.currentTimeMillis()): String {
        val reset = window.countdown ?: countdown(window.resetIso, now)
        if (window.label == "local" && window.remaining == null && reset == null) return "no limit"
        return buildString {
            append(window.label)
            window.remaining?.let { append(' ').append(percentText(it, window.oneDecimal)) }
            if (reset != null) append(" · reset ").append(reset)
            else if (window.remaining == null) append(" window")
        }
    }

    fun percentText(remaining: Float, oneDecimal: Boolean): String {
        val pct = (remaining * 100f).coerceIn(0f, 100f)
        if (!oneDecimal) return "${pct.roundToInt()}%"
        val text = String.format(Locale.US, "%.1f", pct)
        return (if (text == "100.0") "100" else text) + "%"
    }

    /** Compact remaining time until [resetIso]; null when the value is absent or unparseable. */
    fun countdown(resetIso: String?, now: Long = System.currentTimeMillis()): String? {
        if (resetIso.isNullOrBlank()) return null
        val target = runCatching { Instant.parse(resetIso) }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(resetIso).toInstant() }.getOrNull()
            ?: return null
        val minutes = (target.toEpochMilli() - now) / 60_000L
        if (minutes <= 0) return "now"
        val hours = minutes / 60
        val days = hours / 24
        return when {
            days > 0 -> "${days}d ${(hours % 24).toString().padStart(2, '0')}h"
            hours > 0 -> "${hours}h ${(minutes % 60).toString().padStart(2, '0')}m"
            else -> "${minutes}m"
        }
    }
}

/**
 * Recovery hints learned from provider failures (`Retry-After`), keyed by
 * "providerId|groupId". Percentages still come only from a provider that
 * reports them; a hint just turns an unknown reset into a countdown.
 */
object QuotaLive {
    private val mutable = MutableStateFlow<Map<String, Long>>(emptyMap())
    val resets: StateFlow<Map<String, Long>> = mutable

    fun record(provider: ProviderConfig, modelId: String, resetAtMs: Long) {
        if (resetAtMs <= System.currentTimeMillis()) return
        val group = QuotaGroups.forProvider(provider).let { groups ->
            groups.firstOrNull { modelId in it.modelIds } ?: groups.firstOrNull { it.modelIds.isEmpty() }
        } ?: return
        mutable.value = mutable.value + (key(provider.id, group.id) to resetAtMs)
    }

    fun resetIso(providerId: String, groupId: String, resets: Map<String, Long>): String? =
        resets[key(providerId, groupId)]?.takeIf { it > System.currentTimeMillis() }
            ?.let { java.time.Instant.ofEpochMilli(it).toString() }

    private fun key(providerId: String, groupId: String) = "$providerId|$groupId"
}

/**
 * Device-local model → group overrides, so a wrong automatic guess can be
 * fixed without an app update. Key is "providerId|modelKey".
 */
class QuotaGroupPrefs private constructor(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(decode(preferences.getString(KEY, null)))
    val overrides: StateFlow<Map<String, String>> = mutable

    @Synchronized
    fun setGroup(providerId: String, modelKey: String, groupId: String?) {
        val key = key(providerId, modelKey)
        val next = if (groupId.isNullOrBlank()) mutable.value - key else mutable.value + (key to groupId)
        preferences.edit().putString(KEY, org.json.JSONObject(next).toString()).apply()
        mutable.value = next
    }

    fun groupId(providerId: String, modelKey: String): String? = mutable.value[key(providerId, modelKey)]

    private fun decode(raw: String?): Map<String, String> = runCatching {
        val json = org.json.JSONObject(raw ?: return emptyMap())
        json.keys().asSequence().associateWith { json.getString(it) }
    }.getOrDefault(emptyMap())

    companion object {
        private const val FILE = "model-quota-groups"
        private const val KEY = "overrides"
        @Volatile private var instance: QuotaGroupPrefs? = null

        fun get(context: Context): QuotaGroupPrefs = instance ?: synchronized(this) {
            instance ?: QuotaGroupPrefs(context).also { instance = it }
        }

        fun key(providerId: String, modelKey: String) = "$providerId|$modelKey"
    }
}
