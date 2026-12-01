package com.androidharness.appp.agent.mads

/**
 * Internal communication API. Only PM talks to the user; these calls are
 * agent-to-agent. The event bridge forwards them to the existing chat event
 * system so the user sees real coordination, not a second chat screen.
 */
class MadsAgentCommunication(private val orchestrator: MadsAgentOrchestrator) {

    fun callAgent(from: MadsAgentId, target: MadsAgentId, taskId: String? = null, request: String): MadsAgentMessage =
        orchestrator.message(MadsAgentAction.CallAgent(from = from, target = target, taskId = taskId, request = MadsContextOptimizer.pruneContext(request)))

    fun consultAgent(from: MadsAgentId, target: MadsAgentId, taskId: String? = null, question: String): MadsAgentMessage =
        orchestrator.message(MadsAgentAction.ConsultAgent(from = from, target = target, taskId = taskId, question = MadsContextOptimizer.pruneContext(question)))

    fun handoffAgent(
        from: MadsAgentId,
        target: MadsAgentId,
        taskId: String? = null,
        task: String,
        contextSummary: String,
        artifacts: List<String> = emptyList(),
        status: String = "",
    ): MadsAgentMessage =
        orchestrator.message(
            MadsAgentAction.HandoffAgent(
                from = from,
                target = target,
                taskId = taskId,
                task = task,
                contextSummary = MadsContextOptimizer.pruneContext(contextSummary),
                artifacts = artifacts.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                status = status,
            ),
        )

    fun requestRevision(
        from: MadsAgentId,
        target: MadsAgentId = MadsAgentId.DEVELOPER,
        taskId: String? = null,
        reason: String,
        requiredChanges: String = "",
    ): MadsAgentMessage =
        // Routes through orchestrator.requestRevision so maxRevisionRounds is enforced on every path.
        orchestrator.requestRevision(
            taskId = taskId.orEmpty(),
            reason = reason,
            requiredChanges = requiredChanges,
            from = from,
            target = target,
        )

    fun getAgentStatus(from: MadsAgentId, target: MadsAgentId? = null, taskId: String? = null): MadsAgentStatusSnapshot {
        orchestrator.message(MadsAgentAction.GetAgentStatus(from = from, target = target, taskId = taskId))
        return MadsAgentStatusSnapshot(
            agents = orchestrator.directory(),
            requestedTarget = target,
            requestedBy = from,
            taskId = taskId,
        )
    }
}

data class MadsAgentStatusSnapshot(
    val agents: List<MadsAgentDirectoryEntry>,
    val requestedTarget: MadsAgentId?,
    val requestedBy: MadsAgentId,
    val taskId: String?,
)
