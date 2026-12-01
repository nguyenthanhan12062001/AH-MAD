package com.androidharness.appp.agent.mads

/**
 * Runtime registry of the five agents. Descriptors carry identity, role,
 * instruction and model binding; execution state stays in the activity manager.
 */
class MadsAgentRegistry(
    agents: Collection<MadsAgentDescriptor> = MadsAgentId.all.map { MadsAgentDescriptor(it) },
) {
    private val byId: Map<MadsAgentId, MadsAgentDescriptor> = agents.associateBy { it.id }

    init {
        require(byId.size == agents.size) { "Duplicate MADS agent ids" }
        require(MadsAgentId.all.all { it in byId }) { "MADS registry must contain all five agents" }
    }

    val all: List<MadsAgentDescriptor> get() = MadsAgentId.all.map { requireNotNull(byId[it]) }

    val enabled: List<MadsAgentDescriptor> get() = all.filter { it.enabled }

    fun get(id: MadsAgentId): MadsAgentDescriptor? = byId[id]

    fun require(id: MadsAgentId): MadsAgentDescriptor =
        requireNotNull(byId[id]) { "Unknown MADS agent: $id" }

    fun isEnabled(id: MadsAgentId): Boolean = byId[id]?.enabled == true

    /** Agents know who exists, their role and what they are currently doing. */
    fun directory(activities: Map<MadsAgentId, MadsAgentActivity> = emptyMap()): List<MadsAgentDirectoryEntry> =
        all.map { agent ->
            val activity = activities[agent.id]
            MadsAgentDirectoryEntry(
                id = agent.id,
                displayName = agent.displayName,
                role = agent.role,
                responsibilities = agent.responsibilities,
                enabled = agent.enabled,
                status = activity?.status ?: MadsActivityStatus.WAITING,
                currentTaskId = activity?.taskId,
                currentTaskTitle = activity?.taskTitle,
            )
        }

    fun agentsExcept(id: MadsAgentId): List<MadsAgentDescriptor> = all.filter { it.id != id }

    companion object {
        val Default = MadsAgentRegistry()

        fun fromSettings(settings: MadsMultiAgentSettings, base: MadsAgentRegistry = Default): MadsAgentRegistry =
            MadsAgentRegistry(
                base.all.map { agent ->
                    val config = settings.configFor(agent.id)
                    agent.copy(
                        enabled = config.enabled,
                        modelBinding = config.binding,
                        customInstructions = config.customInstructions,
                    )
                },
            )
    }
}

data class MadsAgentDirectoryEntry(
    val id: MadsAgentId,
    val displayName: String,
    val role: MadsAgentRole,
    val responsibilities: List<String>,
    val enabled: Boolean,
    val status: MadsActivityStatus,
    val currentTaskId: String? = null,
    val currentTaskTitle: String? = null,
)
