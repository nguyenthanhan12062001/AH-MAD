package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.AgentMode
import com.androidharness.appp.agent.PermissionMode

/**
 * Narrows the existing AndroidHarness permission system for a MADS agent.
 *
 * It never widens the app permission: the app's [PermissionMode] and approval
 * dialogs still decide whether a tool call runs. The only MADS-specific rules
 * are that PM alone talks to the user / orchestrates, and that an agent cannot
 * assign work on behalf of another agent.
 */
class MadsAgentPermissionManager(
    private val registry: MadsAgentRegistry = MadsAgentRegistry.Default,
) {
    fun permissionsFor(agent: MadsAgentId): Set<MadsAgentPermission> {
        registry.require(agent)
        return MadsAgentPermission.defaultsFor(agent)
    }

    fun can(agent: MadsAgentId, permission: MadsAgentPermission): Boolean =
        permission in permissionsFor(agent)

    fun require(agent: MadsAgentId, permission: MadsAgentPermission) {
        check(can(agent, permission)) { "${agent.displayName} lacks MADS permission $permission" }
    }

    fun canTalkToUser(agent: MadsAgentId): Boolean = agent == MadsAgentId.PROJECT_MANAGER

    fun canOrchestrate(agent: MadsAgentId): Boolean = agent == MadsAgentId.PROJECT_MANAGER

    fun canUseTools(agent: MadsAgentId): Boolean = can(agent, MadsAgentPermission.USE_TOOLS)

    fun canPerformAction(agent: MadsAgentId, action: MadsAgentAction): Boolean = when (action) {
        is MadsAgentAction.CallAgent -> canOrchestrate(agent)
        is MadsAgentAction.ConsultAgent -> can(agent, MadsAgentPermission.REQUEST_CONSULT)
        is MadsAgentAction.HandoffAgent -> can(agent, MadsAgentPermission.REQUEST_HANDOFF)
        is MadsAgentAction.RequestRevision ->
            can(agent, MadsAgentPermission.REQUEST_REVISION) && action.target == MadsAgentId.DEVELOPER
        is MadsAgentAction.GetAgentStatus -> can(agent, MadsAgentPermission.GET_AGENT_STATUS)
    }

    /**
     * Tools are not locked by job title. Every agent runs in ACT so it can use
     * the full registry; the existing permission mode still gates each call.
     * PM is always ACT so it can orchestrate and execute as the central lead.
     */
    fun effectiveAgentMode(agent: MadsAgentId, requested: AgentMode? = null): AgentMode {
        if (agent == MadsAgentId.PROJECT_MANAGER) return AgentMode.ACT
        return requested ?: AgentMode.ACT
    }

    /** App approval stays in force; MADS adds no bypass. */
    fun appRequiresApproval(permissionMode: PermissionMode, writes: Boolean): Boolean = when (permissionMode) {
        PermissionMode.FULL_ACCESS, PermissionMode.FULL_AUTO -> false
        PermissionMode.CONFIRM_ALL -> true
        PermissionMode.CONFIRM_RISKY -> writes
    }
}
