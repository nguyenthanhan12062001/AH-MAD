package com.androidharness.appp.ui.chat.components

import com.androidharness.appp.agent.mads.MadsActivityStatus
import com.androidharness.appp.agent.mads.MadsAgentActivity
import com.androidharness.appp.agent.mads.MadsAgentEvent
import com.androidharness.appp.agent.mads.MadsAgentId

/** Pure UI derivation from real MADS state/events. No fake progress is invented. */
object MadsAgentActivityPresentation {
    fun uiState(
        activities: Map<MadsAgentId, MadsAgentActivity>,
        events: List<MadsAgentEvent>,
    ): MadsAgentActivityUi? {
        if (activities.isEmpty() && events.isEmpty()) return null

        val communications = (
            events.filterIsInstance<MadsAgentEvent.AgentMessage>().take(8).map { event ->
                MadsCommunicationUi(
                    actionName = event.message.action.actionName,
                    from = event.message.from.displayName,
                    to = event.message.to.displayName,
                    content = communicationContent(event).take(600),
                    taskId = event.message.taskId,
                )
            } + events.filterIsInstance<MadsAgentEvent.RevisionRequested>().take(4).map { event ->
                MadsCommunicationUi(
                    actionName = "request_revision",
                    from = event.action.from.displayName,
                    to = event.action.target.displayName,
                    content = event.action.reason +
                        (event.action.requiredChanges.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: ""),
                    taskId = event.action.taskId,
                )
            }
            ).take(12)

        val agents = MadsAgentId.all.map { id ->
            val activity = activities[id]
            val ownEvents = events.filter { it.belongsTo(id) }
            val result = ownEvents.filterIsInstance<MadsAgentEvent.ResultReturned>().lastOrNull()?.result
            MadsAgentUi(
                id = id,
                displayName = id.displayName,
                status = activity?.status ?: MadsActivityStatus.WAITING,
                currentTaskId = activity?.taskId,
                currentTaskTitle = activity?.taskTitle,
                toolName = activity?.toolName,
                message = activity?.message?.take(600),
                resultForPm = result?.summaryForPm?.take(800),
                resultStatus = result?.status?.name,
                isReviewer = id == MadsAgentId.CODE_REVIEWER,
            )
        }

        val running = agents.count { it.status == MadsActivityStatus.RUNNING }
        val queued = agents.count { it.status == MadsActivityStatus.QUEUED }
        val completed = agents.count { it.status == MadsActivityStatus.COMPLETED }
        val failed = agents.count { it.status == MadsActivityStatus.FAILED || it.status == MadsActivityStatus.CANCELLED }
        val waiting = agents.count { it.status == MadsActivityStatus.WAITING }
        val reviewer = agents.firstOrNull { it.isReviewer }
        val revisionRequested = events.filterIsInstance<MadsAgentEvent.RevisionRequested>().isNotEmpty() ||
            events.filterIsInstance<MadsAgentEvent.ResultReturned>().any {
                it.result.agent == MadsAgentId.CODE_REVIEWER &&
                    it.result.status.name in setOf("FAIL", "NEEDS_REVISION", "UNVERIFIED")
            }

        return MadsAgentActivityUi(
            agents = agents,
            communications = communications,
            overall = MadsOverallProgressUi(
                running = running,
                queued = queued,
                completed = completed,
                failed = failed,
                waiting = waiting,
                total = agents.size,
                summary = "PM coordinating · $running running · $queued queued · " +
                    "$completed completed · $failed failed · $waiting waiting",
                reviewerStatus = reviewer?.resultStatus ?: reviewer?.status?.name,
                revisionRequested = revisionRequested,
            ),
        )
    }

    private fun MadsAgentEvent.belongsTo(agent: MadsAgentId): Boolean = when (this) {
        is MadsAgentEvent.ActivityChanged -> activity.agent == agent
        is MadsAgentEvent.TaskAssigned -> assignment.agent == agent
        is MadsAgentEvent.ResultReturned -> result.agent == agent
        is MadsAgentEvent.AgentMessage -> message.from == agent
        is MadsAgentEvent.RevisionRequested -> action.from == agent || action.target == agent
        is MadsAgentEvent.ToolActivity -> this.agent == agent
        is MadsAgentEvent.WorkspaceConflict -> conflict.requester.agent == agent || conflict.holder.agent == agent
        is MadsAgentEvent.BudgetWarning -> false
    }

    private fun communicationContent(event: MadsAgentEvent.AgentMessage): String =
        when (val action = event.message.action) {
            is com.androidharness.appp.agent.mads.MadsAgentAction.CallAgent -> action.request
            is com.androidharness.appp.agent.mads.MadsAgentAction.ConsultAgent -> action.question
            is com.androidharness.appp.agent.mads.MadsAgentAction.HandoffAgent -> "${action.task}\n${action.contextSummary}"
            is com.androidharness.appp.agent.mads.MadsAgentAction.RequestRevision -> "${action.reason}\n${action.requiredChanges}"
            is com.androidharness.appp.agent.mads.MadsAgentAction.GetAgentStatus -> action.target?.displayName ?: "all"
        }
}

data class MadsAgentActivityUi(
    val agents: List<MadsAgentUi>,
    val communications: List<MadsCommunicationUi>,
    val overall: MadsOverallProgressUi,
)

data class MadsAgentUi(
    val id: MadsAgentId,
    val displayName: String,
    val status: MadsActivityStatus,
    val currentTaskId: String?,
    val currentTaskTitle: String?,
    val toolName: String?,
    val message: String?,
    val resultForPm: String?,
    val resultStatus: String?,
    val isReviewer: Boolean,
)

data class MadsCommunicationUi(
    val actionName: String,
    val from: String,
    val to: String,
    val content: String,
    val taskId: String?,
)

data class MadsOverallProgressUi(
    val running: Int,
    val queued: Int,
    val completed: Int,
    val failed: Int,
    val waiting: Int,
    val total: Int,
    val summary: String,
    val reviewerStatus: String?,
    val revisionRequested: Boolean,
)
