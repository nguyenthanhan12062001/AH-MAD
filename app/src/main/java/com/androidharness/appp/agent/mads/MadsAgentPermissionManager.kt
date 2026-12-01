package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.AgentMode
import com.androidharness.appp.agent.PermissionMode

enum class MadsAgentPermission {
    TALK_TO_USER,
    ORCHESTRATE,
    ASSIGN_TASK,
    TRACK_ACTIVITY,
    CONSUME_RESULT,
    MANAGE_BUDGET,
    REQUEST_CONSULT,
    REQUEST_HANDOFF,
    REQUEST_REVISION,
    GET_AGENT_STATUS,
    READ_SOURCE,
    SEARCH_SOURCE,
    READ_DEPENDENCIES,
    RESEARCH,
    ANALYZE,
    REPORT,
    PROPOSE_ARCHITECTURE,
    PLAN_CHANGE,
    ASSESS_IMPACT,
    WRITE_SOURCE,
    EDIT_SOURCE,
    CREATE_SOURCE,
    DELETE_SOURCE,
    RUN_TOOLS,
    REVIEW,
    PASS_FAIL,
    ;

    companion object {
        fun defaultsFor(agent: MadsAgentId): Set<MadsAgentPermission> = when (agent) {
            MadsAgentId.PROJECT_MANAGER -> setOf(
                TALK_TO_USER, ORCHESTRATE, ASSIGN_TASK, TRACK_ACTIVITY, CONSUME_RESULT, MANAGE_BUDGET,
                REQUEST_CONSULT, REQUEST_HANDOFF, REQUEST_REVISION, GET_AGENT_STATUS,
            )
            MadsAgentId.ANALYST -> setOf(
                READ_SOURCE, SEARCH_SOURCE, READ_DEPENDENCIES, RESEARCH, ANALYZE, REPORT,
                REQUEST_CONSULT, REQUEST_HANDOFF, GET_AGENT_STATUS,
            )
            MadsAgentId.ARCHITECT -> setOf(
                READ_SOURCE, SEARCH_SOURCE, READ_DEPENDENCIES, ANALYZE, REPORT,
                PROPOSE_ARCHITECTURE, PLAN_CHANGE, ASSESS_IMPACT,
                REQUEST_CONSULT, REQUEST_HANDOFF, GET_AGENT_STATUS,
            )
            MadsAgentId.DEVELOPER -> setOf(
                READ_SOURCE, SEARCH_SOURCE, ANALYZE, REPORT,
                WRITE_SOURCE, EDIT_SOURCE, CREATE_SOURCE, DELETE_SOURCE, RUN_TOOLS,
                REQUEST_CONSULT, REQUEST_HANDOFF, GET_AGENT_STATUS,
            )
            MadsAgentId.CODE_REVIEWER -> setOf(
                READ_SOURCE, SEARCH_SOURCE, READ_DEPENDENCIES, ANALYZE, REPORT,
                REVIEW, PASS_FAIL, REQUEST_REVISION, GET_AGENT_STATUS,
            )
        }
    }
}

enum class MadsFileAction { READ, WRITE, EDIT, DELETE }

data class MadsPermissionDecision(
    /** AH-MADS does not deny. Existing AndroidHarness permission/approval still must allow execution. */
    val agentAllows: Boolean,
    /** Existing app permission mode still controls whether user approval is required. */
    val appRequiresApproval: Boolean,
    val permissionMode: PermissionMode,
    val agentMode: AgentMode,
    val reason: String? = null,
)

/** Narrows existing permissions per agent; never widens AndroidHarness permission. */
class MadsAgentPermissionManager(
    private val registry: MadsAgentRegistry = MadsAgentRegistry.Default,
) {
    fun permissionsFor(agent: MadsAgentId): Set<MadsAgentPermission> = registry.require(agent).permissions

    fun can(agent: MadsAgentId, permission: MadsAgentPermission): Boolean =
        permission in registry.require(agent).permissions

    fun require(agent: MadsAgentId, permission: MadsAgentPermission) {
        check(can(agent, permission)) { "${agent.displayName} lacks MADS permission $permission" }
    }

    fun canTalkToUser(agent: MadsAgentId): Boolean = agent == MadsAgentId.PROJECT_MANAGER

    fun canAssign(agent: MadsAgentId): Boolean = agent == MadsAgentId.PROJECT_MANAGER

    fun canPerformAction(agent: MadsAgentId, action: MadsAgentAction): Boolean = when (action) {
        is MadsAgentAction.CallAgent -> can(agent, MadsAgentPermission.REQUEST_CONSULT) || can(agent, MadsAgentPermission.ORCHESTRATE)
        is MadsAgentAction.ConsultAgent -> can(agent, MadsAgentPermission.REQUEST_CONSULT)
        is MadsAgentAction.HandoffAgent -> can(agent, MadsAgentPermission.REQUEST_HANDOFF)
        is MadsAgentAction.RequestRevision -> can(agent, MadsAgentPermission.REQUEST_REVISION)
        is MadsAgentAction.GetAgentStatus -> can(agent, MadsAgentPermission.GET_AGENT_STATUS)
    }

    fun effectiveAgentMode(agent: MadsAgentId): AgentMode =
        if (agent == MadsAgentId.DEVELOPER) AgentMode.ACT else AgentMode.PLAN

    fun decision(
        agent: MadsAgentId,
        action: MadsFileAction,
        permissionMode: PermissionMode,
    ): MadsPermissionDecision {
        val agentMode = effectiveAgentMode(agent)
        val agentAllows = when (action) {
            MadsFileAction.READ -> can(agent, MadsAgentPermission.READ_SOURCE) || agent == MadsAgentId.PROJECT_MANAGER
            MadsFileAction.WRITE,
            MadsFileAction.EDIT,
            MadsFileAction.DELETE,
            -> agent == MadsAgentId.DEVELOPER && agentMode == AgentMode.ACT
        }
        val appRequiresApproval = when (action) {
            MadsFileAction.READ -> permissionMode == PermissionMode.CONFIRM_ALL
            MadsFileAction.WRITE,
            MadsFileAction.EDIT,
            MadsFileAction.DELETE,
            -> when (permissionMode) {
                PermissionMode.FULL_ACCESS, PermissionMode.FULL_AUTO -> false
                PermissionMode.CONFIRM_ALL, PermissionMode.CONFIRM_RISKY -> true
            }
        }
        return MadsPermissionDecision(
            agentAllows = agentAllows,
            appRequiresApproval = appRequiresApproval,
            permissionMode = permissionMode,
            agentMode = agentMode,
            reason = if (agentAllows) null else "${agent.displayName} không có quyền MADS ${action.name}",
        )
    }
}
