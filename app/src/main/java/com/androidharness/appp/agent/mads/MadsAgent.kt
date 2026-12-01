package com.androidharness.appp.agent.mads

/**
 * AH-MADS Phase 1 foundation.
 *
 * This package is additive on top of AndroidHarness' existing AgentEngine,
 * SubagentRuns, provider/model catalog and permission system. It does not
 * create a second LLM transport, provider registry, workspace or build module.
 */

enum class MadsAgentRole {
    PROJECT_MANAGER,
    ANALYST,
    ARCHITECT,
    DEVELOPER,
    CODE_REVIEWER,
}

enum class MadsAgentId(
    val displayName: String,
    val role: MadsAgentRole,
    val responsibilities: List<String>,
) {
    PROJECT_MANAGER(
        displayName = "Project Manager",
        role = MadsAgentRole.PROJECT_MANAGER,
        responsibilities = listOf(
            "Điều phối", "phân tích yêu cầu", "giao việc", "trao đổi với người dùng",
            "theo dõi tiến độ", "tổng hợp kết quả", "xử lý lỗi", "quản lý ngân sách",
        ),
    ),
    ANALYST(
        displayName = "Analyst",
        role = MadsAgentRole.ANALYST,
        responsibilities = listOf("phân tích source", "tìm lỗi", "nghiên cứu nguyên nhân", "nghiên cứu yêu cầu", "báo cáo"),
    ),
    ARCHITECT(
        displayName = "Architect",
        role = MadsAgentRole.ARCHITECT,
        responsibilities = listOf("thiết kế kiến trúc", "giải pháp", "kế hoạch triển khai", "đánh giá tác động"),
    ),
    DEVELOPER(
        displayName = "Developer",
        role = MadsAgentRole.DEVELOPER,
        responsibilities = listOf("viết code", "chỉnh sửa source", "triển khai giải pháp", "báo cáo file đã sửa"),
    ),
    CODE_REVIEWER(
        displayName = "Code Reviewer",
        role = MadsAgentRole.CODE_REVIEWER,
        responsibilities = listOf("kiểm tra thay đổi", "phát hiện lỗi", "đánh giá chất lượng", "PASS/FAIL kèm lý do"),
    );

    companion object {
        val all: List<MadsAgentId> = entries.toList()
    }
}

/**
 * Model selection is a binding, not a hardcoded endpoint/provider/model.
 * Null provider/model means "inherit existing AndroidHarness selection".
 * Provider ids and model ids must come from ProviderRepository/ModelCatalog.
 */
@kotlinx.serialization.Serializable
data class MadsModelBinding(
    val providerId: String? = null,
    val modelId: String? = null,
    val fallback: MadsModelFallback = MadsModelFallback.FOLLOW_ACTIVE,
)

@kotlinx.serialization.Serializable
enum class MadsModelFallback {
    NONE,
    FOLLOW_ACTIVE,
    FOLLOW_PARENT,
    FOLLOW_SUBAGENT,
}

data class MadsAgentDescriptor(
    val id: MadsAgentId,
    val displayName: String = id.displayName,
    val role: MadsAgentRole = id.role,
    val responsibilities: List<String> = id.responsibilities,
    val permissions: Set<MadsAgentPermission> = MadsAgentPermission.defaultsFor(id),
    /** Stable key for later Settings/DataStore persistence. Not a model name. */
    val modelBindingKey: String = "mads.model.${id.name.lowercase()}",
    val modelBinding: MadsModelBinding = MadsModelBinding(),
) {
    val knows: String get() = responsibilities.joinToString("; ")
}

/** Internal message; chain-of-thought/private analysis is intentionally not represented. */
data class MadsAgentMessage(
    val from: MadsAgentId,
    val to: MadsAgentId,
    val taskId: String?,
    val action: MadsAgentAction,
    val content: String = "",
)

sealed interface MadsAgentAction {
    val actionName: String
    val from: MadsAgentId
    val taskId: String?

    data class CallAgent(
        override val from: MadsAgentId,
        val target: MadsAgentId,
        override val taskId: String? = null,
        val request: String,
    ) : MadsAgentAction { override val actionName: String = "call_agent" }

    data class ConsultAgent(
        override val from: MadsAgentId,
        val target: MadsAgentId,
        override val taskId: String? = null,
        val question: String,
    ) : MadsAgentAction { override val actionName: String = "consult_agent" }

    data class HandoffAgent(
        override val from: MadsAgentId,
        val target: MadsAgentId,
        override val taskId: String? = null,
        val task: String,
        val contextSummary: String,
    ) : MadsAgentAction { override val actionName: String = "handoff_agent" }

    data class RequestRevision(
        override val from: MadsAgentId,
        val target: MadsAgentId = MadsAgentId.DEVELOPER,
        override val taskId: String? = null,
        val reason: String,
        val requiredChanges: String = "",
    ) : MadsAgentAction { override val actionName: String = "request_revision" }

    data class GetAgentStatus(
        override val from: MadsAgentId,
        val target: MadsAgentId? = null,
        override val taskId: String? = null,
    ) : MadsAgentAction { override val actionName: String = "get_agent_status" }
}

enum class MadsActivityStatus { WAITING, RUNNING, COMPLETED, FAILED }

data class MadsAgentActivity(
    val agent: MadsAgentId,
    val status: MadsActivityStatus = MadsActivityStatus.WAITING,
    val taskId: String? = null,
    val taskTitle: String? = null,
    val message: String? = null,
    val updatedAtMs: Long = 0L,
)
