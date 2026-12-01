package com.androidharness.appp.agent.mads

/**
 * Context pruning for handoffs. Only real task text and results are used; the
 * full chat history is never forwarded to every agent. Duplicate lines and
 * unrelated files are dropped before they cost tokens.
 */
object MadsContextOptimizer {
    const val DEFAULT_HANDOFF_CHARS = 4_000
    const val DEFAULT_PM_SUMMARY_CHARS = 800

    fun pruneContext(text: String, maxChars: Int = DEFAULT_HANDOFF_CHARS): String {
        if (maxChars <= 0) return ""
        val normalized = text.trim()
            .replace(Regex("\\n{3,}"), "\n\n")
            .replace(Regex("[ \\t]{2,}"), " ")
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

    /** Keep only files relevant to the task; otherwise preserve order and cap. */
    fun relevantFiles(paths: List<String>, keywords: List<String> = emptyList(), max: Int = 20): List<String> {
        val distinct = paths.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val filtered = if (keywords.isEmpty()) distinct else distinct.filter { path ->
            keywords.any { keyword -> keyword.isNotBlank() && path.contains(keyword, ignoreCase = true) }
        }
        return filtered.take(max)
    }

    /** Snippets around keywords instead of whole source files. */
    fun relevantSnippets(
        text: String,
        keywords: List<String>,
        maxSnippets: Int = 4,
        contextChars: Int = 600,
    ): List<String> {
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

    /** Reuse completed results; do not ask another agent to re-analyse the same thing. */
    fun reusablePriorResults(results: List<MadsAgentResult>, max: Int = 6): List<String> =
        results.filter { it.summaryForPm.isNotBlank() || it.output.isNotBlank() }
            .takeLast(max)
            .map { "- ${it.agent.displayName} ${it.status.name}: ${pruneContext(it.summaryForPm, DEFAULT_PM_SUMMARY_CHARS)}" }
            .distinct()

    /** Compact brief for the PM's final answer: what happened, not the full transcripts. */
    fun pmSynthesisBrief(
        request: String,
        results: List<MadsAgentResult>,
        verdict: MadsReviewVerdict?,
        status: String? = null,
        stoppedReason: String? = null,
    ): String = buildString {
        appendLine("User request:")
        appendLine(pruneContext(request, 2_000))
        appendLine()
        appendLine("Agent results:")
        reusablePriorResults(results, 8).forEach { appendLine(it) }
        val failed = results.filter {
            it.status == MadsAgentResultStatus.FAILED || it.status == MadsAgentResultStatus.FAIL ||
                it.status == MadsAgentResultStatus.NEEDS_REVISION || it.status == MadsAgentResultStatus.UNVERIFIED
        }
        if (failed.isNotEmpty()) {
            appendLine()
            appendLine("Unresolved agents (still answer the user; do not pretend these finished):")
            failed.take(6).forEach { appendLine("- ${it.agent.displayName} ${it.status.name}: ${pruneContext(it.summaryForPm, DEFAULT_PM_SUMMARY_CHARS)}") }
        }
        verdict?.let {
            appendLine()
            appendLine("Reviewer verdict: ${it.status.name}")
            it.reasons.take(6).forEach { reason -> appendLine("- $reason") }
        }
        status?.let { appendLine(); appendLine("Execution status: $it") }
        stoppedReason?.let { appendLine("Stopped: ${pruneContext(it, 400)}") }
        appendLine()
        append("Answer the user directly in their language and match their tone. Include only what helps; ")
        append("summarize completed work, files changed, verification, and anything unresolved when relevant. ")
        append("Never claim an agent finished if it FAILED or is UNVERIFIED. ")
        append("Only you answer the user; reuse these results, do not re-run agents, and do not recount other agents' tokens. ")
        append("Do not force a report format or mention private reasoning.")
    }
}
