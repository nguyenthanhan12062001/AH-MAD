package com.androidharness.appp.agent.mads

class MadsAgentRegistry(
    agents: Collection<MadsAgentDescriptor> = MadsAgentId.all.map { MadsAgentDescriptor(it) },
) {
    private val byId: Map<MadsAgentId, MadsAgentDescriptor> = agents.associateBy { it.id }

    init {
        require(byId.size == agents.size) { "Duplicate MADS agent ids" }
        require(MadsAgentId.all.all { it in byId }) { "MADS registry must contain all five agents" }
    }

    val all: List<MadsAgentDescriptor> get() = MadsAgentId.all.map { requireNotNull(byId[it]) }

    fun get(id: MadsAgentId): MadsAgentDescriptor? = byId[id]

    fun require(id: MadsAgentId): MadsAgentDescriptor =
        requireNotNull(byId[id]) { "Unknown MADS agent: $id" }

    /** Agent biết ai tồn tại, vai trò nào và đang được biết là phụ trách việc gì. */
    fun directory(activities: Map<MadsAgentId, MadsAgentActivity> = emptyMap()): List<MadsAgentDirectoryEntry> =
        all.map { agent ->
            val activity = activities[agent.id]
            MadsAgentDirectoryEntry(
                id = agent.id,
                displayName = agent.displayName,
                role = agent.role,
                responsibilities = agent.responsibilities,
                permissions = agent.permissions,
                status = activity?.status ?: MadsActivityStatus.WAITING,
                currentTaskId = activity?.taskId,
                currentTaskTitle = activity?.taskTitle,
            )
        }

    fun agentsExcept(id: MadsAgentId): List<MadsAgentDescriptor> = all.filter { it.id != id }

    companion object {
        val Default = MadsAgentRegistry()

        /** Apply persisted Phase 5 model bindings; still no hardcoded provider/model. */
        fun fromSettings(settings: MadsMultiAgentSettings, base: MadsAgentRegistry = Default): MadsAgentRegistry =
            MadsAgentRegistry(
                base.all.map { agent ->
                    agent.copy(modelBinding = settings.bindingFor(agent.id))
                },
            )
    }
}

data class MadsAgentDirectoryEntry(
    val id: MadsAgentId,
    val displayName: String,
    val role: MadsAgentRole,
    val responsibilities: List<String>,
    val permissions: Set<MadsAgentPermission>,
    val status: MadsActivityStatus,
    val currentTaskId: String? = null,
    val currentTaskTitle: String? = null,
)
