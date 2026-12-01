package com.androidharness.appp.agent.mads

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** Events published by the real runtime. No fake progress is generated here. */
sealed interface MadsAgentEvent {
    data class ActivityChanged(val activity: MadsAgentActivity) : MadsAgentEvent
    data class TaskAssigned(val assignment: MadsAssignment) : MadsAgentEvent
    data class ResultReturned(val result: MadsAgentResult) : MadsAgentEvent
    data class AgentMessage(val message: MadsAgentMessage) : MadsAgentEvent
    data class RevisionRequested(val action: MadsAgentAction.RequestRevision) : MadsAgentEvent
    data class ToolActivity(val agent: MadsAgentId, val taskId: String?, val toolName: String) : MadsAgentEvent
    data class WorkspaceConflict(val conflict: MadsWorkspaceConflict) : MadsAgentEvent
    data class BudgetWarning(val message: String) : MadsAgentEvent
}

/**
 * App-wide agent state. One instance lives in AppContainer; every agent writes
 * its own record, so contexts never mix even though the manager is shared.
 */
class MadsAgentActivityManager(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    initial: Map<MadsAgentId, MadsAgentActivity> = MadsAgentId.all.associateWith {
        MadsAgentActivity(agent = it, status = MadsActivityStatus.WAITING, updatedAtMs = clockMs())
    },
) {
    private val _activities = MutableStateFlow(initial)
    val activities: StateFlow<Map<MadsAgentId, MadsAgentActivity>> = _activities.asStateFlow()

    private val _events = MutableSharedFlow<MadsAgentEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<MadsAgentEvent> = _events.asSharedFlow()

    /** Chat that owns the current activity, so the panel never leaks into other chats. */
    private val _sessionId = MutableStateFlow<String?>(null)
    val sessionId: StateFlow<String?> = _sessionId.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** True only when no other MADS run owns this shared manager. */
    fun canBegin(sessionId: String): Boolean = !_running.value || _sessionId.value == sessionId

    /** Starts a fresh MADS run for [sessionId]: statuses reset, ownership set. */
    fun begin(sessionId: String) {
        _sessionId.value = sessionId
        _running.value = true
        reset()
    }

    /** Leaves MADS mode so a later normal run never shows stale agent activity. */
    fun clearSession() {
        _sessionId.value = null
        _running.value = false
    }

    /** Ends a run only when it still owns the shared manager. */
    fun end(sessionId: String) {
        if (_sessionId.value == sessionId) clearSession()
    }

    fun snapshot(): Map<MadsAgentId, MadsAgentActivity> = _activities.value

    fun statusOf(agent: MadsAgentId): MadsActivityStatus =
        _activities.value[agent]?.status ?: MadsActivityStatus.WAITING

    fun update(
        agent: MadsAgentId,
        status: MadsActivityStatus,
        taskId: String? = _activities.value[agent]?.taskId,
        taskTitle: String? = _activities.value[agent]?.taskTitle,
        message: String? = null,
        toolName: String? = null,
    ): MadsAgentActivity {
        val current = _activities.value[agent] ?: MadsAgentActivity(agent)
        val updated = current.copy(
            status = status,
            taskId = taskId,
            taskTitle = taskTitle,
            message = message,
            toolName = toolName ?: if (status == MadsActivityStatus.RUNNING) current.toolName else null,
            updatedAtMs = clockMs(),
        )
        _activities.value = _activities.value + (agent to updated)
        _events.tryEmit(MadsAgentEvent.ActivityChanged(updated))
        return updated
    }

    fun reset(agents: Collection<MadsAgentId> = MadsAgentId.all) {
        agents.forEach { agent ->
            _activities.value = _activities.value + (agent to MadsAgentActivity(
                agent = agent,
                status = MadsActivityStatus.WAITING,
                updatedAtMs = clockMs(),
            ))
        }
    }

    fun emitMessage(message: MadsAgentMessage): Boolean =
        _events.tryEmit(MadsAgentEvent.AgentMessage(message))

    fun emitTaskAssigned(assignment: MadsAssignment): Boolean =
        _events.tryEmit(MadsAgentEvent.TaskAssigned(assignment))

    fun emitResultReturned(result: MadsAgentResult): Boolean =
        _events.tryEmit(MadsAgentEvent.ResultReturned(result))

    fun emitRevisionRequested(action: MadsAgentAction.RequestRevision): Boolean =
        _events.tryEmit(MadsAgentEvent.RevisionRequested(action))

    fun emitToolActivity(agent: MadsAgentId, taskId: String?, toolName: String): Boolean =
        _events.tryEmit(MadsAgentEvent.ToolActivity(agent, taskId, toolName))

    fun emitConflict(conflict: MadsWorkspaceConflict): Boolean =
        _events.tryEmit(MadsAgentEvent.WorkspaceConflict(conflict))

    fun emitBudgetWarning(message: String): Boolean =
        _events.tryEmit(MadsAgentEvent.BudgetWarning(message))
}
