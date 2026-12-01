package com.androidharness.appp.agent.mads

/** Reviewer result. Only PASS/FAIL with reasons; no hidden chain-of-thought. */
enum class MadsReviewStatus { PASS, FAIL }

data class MadsReviewVerdict(
    val status: MadsReviewStatus,
    val reasons: List<String>,
    val requiredChanges: List<String> = emptyList(),
    val reviewer: MadsAgentId = MadsAgentId.CODE_REVIEWER,
    val result: MadsAgentResult? = null,
) {
    val passed: Boolean get() = status == MadsReviewStatus.PASS
}

object MadsReviewer {
    /** Reviewer must explicitly return PASS or FAIL. */
    fun verdictFor(result: MadsAgentResult): MadsReviewVerdict {
        require(result.agent == MadsAgentId.CODE_REVIEWER) { "Review verdict must come from Code Reviewer" }
        return when (result.status) {
            MadsAgentResultStatus.PASS -> MadsReviewVerdict(
                status = MadsReviewStatus.PASS,
                reasons = listOf(result.summaryForPm.ifBlank { "Reviewer PASS" }),
                result = result,
            )
            MadsAgentResultStatus.FAIL,
            MadsAgentResultStatus.NEEDS_REVISION,
            -> MadsReviewVerdict(
                status = MadsReviewStatus.FAIL,
                reasons = listOf(result.summaryForPm.ifBlank { "Reviewer FAIL" }),
                requiredChanges = listOf(result.summaryForPm).filter { it.isNotBlank() },
                result = result,
            )
            MadsAgentResultStatus.COMPLETED -> MadsReviewVerdict(
                status = MadsReviewStatus.FAIL,
                reasons = listOf("Reviewer completed without explicit PASS/FAIL"),
                requiredChanges = listOf("Return explicit Reviewer PASS or FAIL with concrete reasons."),
                result = result,
            )
            MadsAgentResultStatus.FAILED -> MadsReviewVerdict(
                status = MadsReviewStatus.FAIL,
                reasons = listOf(result.summaryForPm.ifBlank { "Reviewer failed" }),
                requiredChanges = listOf("Reviewer could not complete; retry review after checking current changes."),
                result = result,
            )
        }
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
