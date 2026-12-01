package com.androidharness.appp.agent.mads

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface MadsAgentEvent {
    data class ActivityChanged(val activity: MadsAgentActivity) : MadsAgentEvent
    data class TaskAssigned(val assignment: MadsAssignment) : MadsAgentEvent
    data class ResultReturned(val result: MadsAgentResult) : MadsAgentEvent
    data class AgentMessage(val message: MadsAgentMessage) : MadsAgentEvent
    data class RevisionRequested(val action: MadsAgentAction.RequestRevision) : MadsAgentEvent
}

/** Runtime state only; no fake progress. Real progress must come from executed work/events. */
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

    fun snapshot(): Map<MadsAgentId, MadsAgentActivity> = _activities.value

    fun statusOf(agent: MadsAgentId): MadsActivityStatus = _activities.value[agent]?.status ?: MadsActivityStatus.WAITING

    fun update(
        agent: MadsAgentId,
        status: MadsActivityStatus,
        taskId: String? = _activities.value[agent]?.taskId,
        taskTitle: String? = _activities.value[agent]?.taskTitle,
        message: String? = null,
    ): MadsAgentActivity {
        val now = clockMs()
        val updated = (_activities.value[agent] ?: MadsAgentActivity(agent)).copy(
            status = status,
            taskId = taskId,
            taskTitle = taskTitle,
            message = message,
            updatedAtMs = now,
        )
        _activities.value = _activities.value + (agent to updated)
        _events.tryEmit(MadsAgentEvent.ActivityChanged(updated))
        return updated
    }

    fun emitMessage(message: MadsAgentMessage): Boolean =
        _events.tryEmit(MadsAgentEvent.AgentMessage(message))

    fun emitTaskAssigned(assignment: MadsAssignment): Boolean =
        _events.tryEmit(MadsAgentEvent.TaskAssigned(assignment))

    fun emitResultReturned(result: MadsAgentResult): Boolean =
        _events.tryEmit(MadsAgentEvent.ResultReturned(result))

    fun emitRevisionRequested(action: MadsAgentAction.RequestRevision): Boolean =
        _events.tryEmit(MadsAgentEvent.RevisionRequested(action))
}
