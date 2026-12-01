package com.androidharness.appp.agent.mads

/**
 * Phase 6 context pruning. Uses real text/results only; no hidden analysis.
 * Reduces duplicate content and keeps handoffs small.
 */
object MadsContextOptimizer {
    const val DEFAULT_HANDOFF_CHARS = 2_000
    const val DEFAULT_PM_SUMMARY_CHARS = 600

    fun pruneContext(text: String, maxChars: Int = DEFAULT_HANDOFF_CHARS): String {
        if (maxChars <= 0) return ""
        val normalized = text.trim().replace(Regex("\\n{3,}"), "\n\n").replace(Regex("[ \\t]{2,}"), " ")
        val deduped = dedupeLines(normalized)
        return if (deduped.length <= maxChars) deduped else deduped.take(maxChars - 1) + "…"
    }

    fun dedupeLines(text: String): String {
        val seen = LinkedHashSet<String>()
        text.lineSequence().forEach { line -> seen.add(line.trimEnd()) }
        return seen.joinToString("\n").trim()
    }

    fun summarizeForHandoff(text: String, maxChars: Int = DEFAULT_HANDOFF_CHARS): String =
        pruneContext(text, maxChars)

    /** Keep only relevant files when caller supplies keywords; otherwise preserve order and cap. */
    fun relevantFiles(paths: List<String>, keywords: List<String> = emptyList(), max: Int = 20): List<String> {
        val distinct = paths.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val filtered = if (keywords.isEmpty()) distinct else distinct.filter { path ->
            keywords.any { keyword -> keyword.isNotBlank() && path.contains(keyword, ignoreCase = true) }
        }
        return filtered.take(max)
    }

    /** Snippets around relevant keywords instead of sending entire source files. */
    fun relevantSnippets(text: String, keywords: List<String>, maxSnippets: Int = 4, contextChars: Int = 400): List<String> {
        if (keywords.isEmpty() || maxSnippets <= 0) return emptyList()
        val lines = text.lineSequence().toList()
        val needles = keywords.filter { it.isNotBlank() }
        val out = LinkedHashSet<String>()
        lines.forEachIndexed { index, _ ->
            val snippet = lines.subList(maxOf(0, index - 3), minOf(lines.size, index + 4)).joinToString("\n")
            if (needles.any { snippet.contains(it, ignoreCase = true) }) out += pruneContext(snippet, contextChars)
        }
        return out.take(maxSnippets)
    }

    /** Reuse completed results; do not ask another agent to re-analyze the same thing. */
    fun reusablePriorResults(results: List<MadsAgentResult>, max: Int = 6): List<String> =
        results.filter { it.summaryForPm.isNotBlank() || it.output.isNotBlank() }
            .takeLast(max)
            .map { "- ${it.agent.displayName} ${it.status.name}: ${pruneContext(it.summaryForPm, DEFAULT_PM_SUMMARY_CHARS)}" }
            .distinct()
}
