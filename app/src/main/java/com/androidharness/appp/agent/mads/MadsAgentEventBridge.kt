package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.AgentEvent
import com.androidharness.appp.agent.SubagentRuns
import com.androidharness.appp.tools.SecretRedactor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Phase 3 wiring to AndroidHarness' existing event/subagent system.
 * Emits only real events. No chain-of-thought, no fake progress, no new UI chat.
 */
object MadsAgentEventBridge {

    fun toAgentEvents(event: MadsAgentEvent, toolCallId: String): List<AgentEvent> = when (event) {
        is MadsAgentEvent.ActivityChanged -> listOf(AgentEvent.SubagentStep(toolCallId, safe(lineFor(event.activity), 800)))
        is MadsAgentEvent.TaskAssigned -> listOf(AgentEvent.SubagentStep(toolCallId, safe(taskLine(event.assignment), 600)))
        is MadsAgentEvent.ResultReturned -> listOf(
            AgentEvent.SubagentStep(toolCallId, safe(resultLine(event.result), 1000)),
            AgentEvent.SubagentPreview(toolCallId, safe(event.result.summaryForPm, 360)),
        )
        is MadsAgentEvent.AgentMessage -> listOf(AgentEvent.SubagentStep(toolCallId, safe(messageLine(event.message), 1000)))
        is MadsAgentEvent.RevisionRequested -> listOf(AgentEvent.SubagentStep(toolCallId, safe(revisionLine(event.action), 1000)))
    }

    fun launch(
        scope: CoroutineScope,
        activityManager: MadsAgentActivityManager,
        eventSink: suspend (AgentEvent) -> Unit,
        sessionId: String,
        taskToolCallId: String,
        subagentRuns: SubagentRuns? = null,
    ): Job = scope.launch {
        activityManager.events.collect { madsEvent ->
            val agentEvents = toAgentEvents(madsEvent, taskToolCallId)
            for (event in agentEvents) {
                eventSink(event)
                subagentRuns?.record(sessionId, taskToolCallId, event)
            }
        }
    }

    private fun lineFor(activity: MadsAgentActivity): String =
        "[MADS ${activity.agent.displayName} ${activity.status.name}] task=${activity.taskId ?: "-"}" +
            (activity.taskTitle?.takeIf { it.isNotBlank() }?.let { " $it" } ?: "") +
            (activity.message?.takeIf { it.isNotBlank() }?.let { " :: ${it.take(600)}" } ?: "")

    private fun taskLine(assignment: MadsAssignment): String =
        "[MADS assigned] ${assignment.assignedBy.displayName} -> ${assignment.agent.displayName}: ${assignment.title.take(400)}"

    private fun resultLine(result: MadsAgentResult): String =
        "[MADS result] ${result.agent.displayName} ${result.status.name}: ${result.summaryForPm.take(800)}"

    private fun messageLine(message: MadsAgentMessage): String =
        "[MADS ${message.action.actionName}] ${message.from.displayName} -> ${message.to.displayName}: ${actionContent(message.action).take(600)}"

    private fun revisionLine(action: MadsAgentAction.RequestRevision): String =
        "[MADS request_revision] ${action.from.displayName} -> ${action.target.displayName}: ${action.reason.take(600)}" +
            (action.requiredChanges.takeIf { it.isNotBlank() }?.let { " :: ${it.take(600)}" } ?: "")

    private fun safe(text: String, maxChars: Int): String = SecretRedactor.redact(text).take(maxChars)

    private fun actionContent(action: MadsAgentAction): String = when (action) {
        is MadsAgentAction.CallAgent -> action.request
        is MadsAgentAction.ConsultAgent -> action.question
        is MadsAgentAction.HandoffAgent -> "${action.task}\n${action.contextSummary}"
        is MadsAgentAction.RequestRevision -> "${action.reason}\n${action.requiredChanges}"
        is MadsAgentAction.GetAgentStatus -> action.target?.displayName ?: "all"
    }

}
