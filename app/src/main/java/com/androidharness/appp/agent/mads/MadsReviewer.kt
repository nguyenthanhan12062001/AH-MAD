package com.androidharness.appp.agent.mads

/** Reviewer verdict. Only the verdict and public reasons are kept; no hidden reasoning. */
enum class MadsReviewStatus { PASS, FAIL, NEEDS_REVISION, UNVERIFIED }

data class MadsReviewVerdict(
    val status: MadsReviewStatus,
    val reasons: List<String>,
    val requiredChanges: List<String> = emptyList(),
    val reviewer: MadsAgentId = MadsAgentId.CODE_REVIEWER,
    val result: MadsAgentResult? = null,
) {
    val passed: Boolean get() = status == MadsReviewStatus.PASS
    val needsRevision: Boolean get() = status == MadsReviewStatus.NEEDS_REVISION
    val blocked: Boolean get() = status == MadsReviewStatus.FAIL || status == MadsReviewStatus.NEEDS_REVISION
}

/**
 * Parses the Reviewer's explicit verdict. A reviewer that answered without a
 * verdict is UNVERIFIED, never a silent PASS.
 */
object MadsReviewer {
    private val verdictLine = Regex(
        """(?im)^\s*(?:verdict\s*[:=-]\s*)?(PASS|FAIL|NEEDS\s+REVISION|UNVERIFIED)\b""",
    )

    fun verdictFor(result: MadsAgentResult): MadsReviewVerdict {
        require(result.agent == MadsAgentId.CODE_REVIEWER) { "Review verdict must come from Code Reviewer" }
        val fromStatus = when (result.status) {
            MadsAgentResultStatus.PASS -> MadsReviewStatus.PASS
            MadsAgentResultStatus.FAIL -> MadsReviewStatus.FAIL
            MadsAgentResultStatus.NEEDS_REVISION -> MadsReviewStatus.NEEDS_REVISION
            MadsAgentResultStatus.UNVERIFIED -> MadsReviewStatus.UNVERIFIED
            MadsAgentResultStatus.FAILED -> MadsReviewStatus.UNVERIFIED
            MadsAgentResultStatus.COMPLETED, MadsAgentResultStatus.CANCELLED -> null
        }
        val parsed = parseVerdict(result.output) ?: parseVerdict(result.summaryForPm)
        val status = fromStatus ?: parsed ?: MadsReviewStatus.UNVERIFIED
        val reasons = publicReasons(result)
        return MadsReviewVerdict(
            status = status,
            reasons = reasons.ifEmpty { listOf(defaultReason(status)) },
            requiredChanges = if (status == MadsReviewStatus.PASS) emptyList()
            else reasons.ifEmpty { listOf("Return explicit Reviewer PASS, FAIL, NEEDS REVISION or UNVERIFIED with concrete reasons.") },
            result = result,
        )
    }

    /** FAIL wins over NEEDS REVISION, which wins over UNVERIFIED and PASS. */
    fun parseVerdict(text: String): MadsReviewStatus? {
        val found = verdictLine.findAll(text).map { match ->
            match.groupValues[1].uppercase().replace(Regex("\\s+"), " ")
        }.toSet()
        return when {
            "FAIL" in found -> MadsReviewStatus.FAIL
            "NEEDS REVISION" in found -> MadsReviewStatus.NEEDS_REVISION
            "UNVERIFIED" in found -> MadsReviewStatus.UNVERIFIED
            "PASS" in found -> MadsReviewStatus.PASS
            else -> null
        }
    }

    private fun publicReasons(result: MadsAgentResult): List<String> =
        result.output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { verdictLine.matches(it) }
            .take(40)
            .toList()

    private fun defaultReason(status: MadsReviewStatus): String = when (status) {
        MadsReviewStatus.PASS -> "Reviewer PASS"
        MadsReviewStatus.FAIL -> "Reviewer FAIL without a stated reason"
        MadsReviewStatus.NEEDS_REVISION -> "Reviewer requested a revision without a stated reason"
        MadsReviewStatus.UNVERIFIED -> "Reviewer completed without an explicit verdict"
    }
}

data class MadsReviewedExecutionResult(
    val execution: MadsPmExecutionResult,
    val verdict: MadsReviewVerdict,
    val revisionRound: Int,
    val reviewerResults: List<MadsAgentResult>,
    val revisionResults: List<MadsAgentResult>,
    val stoppedReason: String? = null,
)
