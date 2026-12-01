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
    val requestedAgents: List<MadsAgentId>,
    val reason: String,
) {
    /** PM always stays in control; router only suggests minimal helpers. */
    val projectManager: MadsAgentId get() = MadsAgentId.PROJECT_MANAGER
}

class MadsAgentRouter(private val registry: MadsAgentRegistry = MadsAgentRegistry.Default) {

    fun route(kind: MadsRequestKind): MadsRouteDecision = route(kind, kind.defaultOrchestration)

    fun route(kind: MadsRequestKind, orchestration: Boolean): MadsRouteDecision {
        val workflow = if (orchestration) MadsWorkflow.ORCHESTRATION else MadsWorkflow.LIGHTWEIGHT
        val helpers = if (workflow == MadsWorkflow.LIGHTWEIGHT) emptyList() else helpersFor(kind)
        return MadsRouteDecision(
            workflow = workflow,
            kind = kind,
            requestedAgents = (listOf(MadsAgentId.PROJECT_MANAGER) + helpers).distinct(),
            reason = reasonFor(kind, workflow),
        )
    }

    fun classify(requestText: String, touchesMultipleModules: Boolean = false, needsArchitectureChange: Boolean = false): MadsRouteDecision {
        val text = requestText.lowercase()
        val kind = when {
            needsArchitectureChange || listOf("kiến trúc", "architecture", "multi-module", "nhiều module").any { it in text } ->
                MadsRequestKind.ARCHITECTURE_CHANGE
            touchesMultipleModules || listOf("nhiều file", "nhiều module", "multi module", "multiple modules").any { it in text } ->
                MadsRequestKind.MULTI_MODULE_CHANGE
            listOf("tính năng", "feature", "phát triển", "implement", "thêm chức năng").any { it in text } ->
                MadsRequestKind.FEATURE
            listOf("bug phức tạp", "complex bug", "race", "crash", "memory leak", "deadlock").any { it in text } ->
                MadsRequestKind.COMPLEX_BUG
            listOf("sửa nhỏ", "small fix", "sửa lỗi nhỏ", "typo").any { it in text } ->
                MadsRequestKind.SMALL_FIX
            listOf("sửa", "chỉnh", "edit", "rename", "đổi tên").any { it in text } -> MadsRequestKind.SMALL_EDIT
            listOf("giải thích", "explain", "là gì", "how does").any { it in text } -> MadsRequestKind.EXPLAIN_CODE
            listOf("?", "hỏi", "what", "why").any { it in text } -> MadsRequestKind.SIMPLE_QUESTION
            else -> MadsRequestKind.UNKNOWN
        }
        return route(kind)
    }

    fun isKnownAgent(id: MadsAgentId): Boolean = registry.get(id) != null

    private fun helpersFor(kind: MadsRequestKind): List<MadsAgentId> = when (kind) {
        MadsRequestKind.ARCHITECTURE_CHANGE -> listOf(MadsAgentId.ANALYST, MadsAgentId.ARCHITECT, MadsAgentId.DEVELOPER, MadsAgentId.CODE_REVIEWER)
        MadsRequestKind.MULTI_MODULE_CHANGE,
        MadsRequestKind.FEATURE,
        -> listOf(MadsAgentId.ANALYST, MadsAgentId.ARCHITECT, MadsAgentId.DEVELOPER, MadsAgentId.CODE_REVIEWER)
        MadsRequestKind.COMPLEX_BUG -> listOf(MadsAgentId.ANALYST, MadsAgentId.DEVELOPER, MadsAgentId.CODE_REVIEWER)
        MadsRequestKind.UNKNOWN -> listOf(MadsAgentId.ANALYST)
        else -> emptyList()
    }

    private fun reasonFor(kind: MadsRequestKind, workflow: MadsWorkflow): String =
        if (workflow == MadsWorkflow.LIGHTWEIGHT) "PM tự xử lý; không gọi Agent khác máy móc"
        else "Orchestration: chỉ gọi Agent thật sự cần cho $kind"

    private val MadsRequestKind.defaultOrchestration: Boolean
        get() = when (this) {
            MadsRequestKind.ARCHITECTURE_CHANGE,
            MadsRequestKind.MULTI_MODULE_CHANGE,
            MadsRequestKind.FEATURE,
            MadsRequestKind.COMPLEX_BUG,
            -> true
            MadsRequestKind.UNKNOWN -> true // conservative: ask Analyst, not all agents
            else -> false
        }
}
