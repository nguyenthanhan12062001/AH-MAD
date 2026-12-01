package com.androidharness.appp.agent.mads

enum class MadsWorkflow { LIGHTWEIGHT, ORCHESTRATION }

enum class MadsRequestKind {
    SIMPLE_QUESTION,
    EXPLAIN_CODE,
    SMALL_FIX,
    SMALL_EDIT,
    FEATURE,
    MULTI_MODULE_CHANGE,
    COMPLEX_BUG,
    ARCHITECTURE_CHANGE,
    UNKNOWN,
}

data class MadsRouteDecision(
    val workflow: MadsWorkflow,
    val kind: MadsRequestKind,
    /** Suggested helpers; PM may still change the set. PM is never a helper. */
    val suggestedAgents: List<MadsAgentId>,
    val reason: String,
) {
    val projectManager: MadsAgentId get() = MadsAgentId.PROJECT_MANAGER
}

/**
 * Cheap first-pass classification used before any model call. It only suggests
 * a minimal helper set; PM stays in control and may ignore or extend it.
 */
class MadsAgentRouter(private val registry: MadsAgentRegistry = MadsAgentRegistry.Default) {

    fun classify(
        requestText: String,
        touchesMultipleModules: Boolean = false,
        needsArchitectureChange: Boolean = false,
    ): MadsRouteDecision {
        val text = requestText.lowercase()
        val kind = when {
            needsArchitectureChange || listOf("kiến trúc", "architecture", "multi-module", "nhiều module").any { it in text } ->
                MadsRequestKind.ARCHITECTURE_CHANGE
            touchesMultipleModules || listOf("nhiều file", "nhiều module", "multi module", "multiple modules", "toàn bộ dự án").any { it in text } ->
                MadsRequestKind.MULTI_MODULE_CHANGE
            listOf("tính năng", "feature", "phát triển", "implement", "thêm chức năng", "xây dựng").any { it in text } ->
                MadsRequestKind.FEATURE
            listOf("bug phức tạp", "complex bug", "race", "crash", "memory leak", "deadlock", "hồi quy", "regression").any { it in text } ->
                MadsRequestKind.COMPLEX_BUG
            listOf("sửa nhỏ", "small fix", "sửa lỗi nhỏ", "typo").any { it in text } ->
                MadsRequestKind.SMALL_FIX
            listOf("sửa", "chỉnh", "edit", "rename", "đổi tên").any { it in text } -> MadsRequestKind.SMALL_EDIT
            listOf("giải thích", "explain", "là gì", "how does", "hoạt động thế nào").any { it in text } -> MadsRequestKind.EXPLAIN_CODE
            listOf("?", "hỏi", "what", "why", "tại sao").any { it in text } -> MadsRequestKind.SIMPLE_QUESTION
            else -> MadsRequestKind.UNKNOWN
        }
        return route(kind)
    }

    fun route(kind: MadsRequestKind): MadsRouteDecision {
        val workflow = if (kind.defaultOrchestration) MadsWorkflow.ORCHESTRATION else MadsWorkflow.LIGHTWEIGHT
        val helpers = if (workflow == MadsWorkflow.LIGHTWEIGHT) emptyList() else helpersFor(kind)
        return MadsRouteDecision(
            workflow = workflow,
            kind = kind,
            suggestedAgents = helpers.filter { registry.isEnabled(it) },
            reason = if (workflow == MadsWorkflow.LIGHTWEIGHT) {
                "PM handles this request; no helper agent is called mechanically"
            } else {
                "Orchestration: only agents that add value for $kind"
            },
        )
    }

    fun isKnownAgent(id: MadsAgentId): Boolean = registry.get(id) != null

    private fun helpersFor(kind: MadsRequestKind): List<MadsAgentId> = when (kind) {
        MadsRequestKind.ARCHITECTURE_CHANGE ->
            listOf(MadsAgentId.ANALYST, MadsAgentId.ARCHITECT, MadsAgentId.DEVELOPER, MadsAgentId.CODE_REVIEWER)
        MadsRequestKind.MULTI_MODULE_CHANGE,
        MadsRequestKind.FEATURE,
        -> listOf(MadsAgentId.ANALYST, MadsAgentId.ARCHITECT, MadsAgentId.DEVELOPER, MadsAgentId.CODE_REVIEWER)
        MadsRequestKind.COMPLEX_BUG -> listOf(MadsAgentId.ANALYST, MadsAgentId.DEVELOPER, MadsAgentId.CODE_REVIEWER)
        else -> emptyList()
    }

    private val MadsRequestKind.defaultOrchestration: Boolean
        get() = when (this) {
            MadsRequestKind.ARCHITECTURE_CHANGE,
            MadsRequestKind.MULTI_MODULE_CHANGE,
            MadsRequestKind.FEATURE,
            MadsRequestKind.COMPLEX_BUG,
            -> true
            // Plain conversation or a request with no concrete task keyword:
            // PM answers itself; never mechanically spin up Analyst.
            MadsRequestKind.UNKNOWN -> false
            else -> false
        }
}
