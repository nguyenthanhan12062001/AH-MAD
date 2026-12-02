package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.AgentMode
import com.androidharness.appp.agent.PermissionMode
import kotlinx.coroutines.CancellationException
import java.util.UUID

/**
 * Executes the workers requested by the PM model. One assignment -> one real
 * AgentEngine run through the injected executor. No new runtime, provider or
 * workspace is created here.
 */
class MadsDelegation(
    private val orchestrator: MadsAgentOrchestrator,
    private val execute: suspend (MadsAssignment) -> MadsAgentResult,
    private val permissionMode: PermissionMode,
    private val agentMode: AgentMode,
    private val declaredPaths: List<String>,
) {
    private val results = mutableListOf<MadsAgentResult>()
    private val calls = mutableMapOf<MadsAgentId, Int>()

    suspend fun handle(request: MadsDelegateRequest): MadsAgentResult {
        if (request.agent == MadsAgentId.PROJECT_MANAGER) {
            return failed(request.agent, "PM cannot delegate to itself")
        }
        val max = orchestrator.budgetManager.limits().maxRevisionRounds
        if (request.revisionRound > 0 && max > 0 && request.revisionRound > max) {
            return failed(request.agent, "Max revision rounds reached")
        }

        val round = calls[request.agent] ?: 0
        calls[request.agent] = round + 1
        val assignment = try {
            orchestrator.assign(
                agent = request.agent,
                taskId = "mads-${UUID.randomUUID()}",
                title = request.task.take(160),
                instructions = request.task,
                contextSummary = request.context,
                permissionMode = permissionMode,
                agentMode = agentMode,
                scopePaths = (declaredPaths + request.files).distinct(),
                revisionRound = request.revisionRound.coerceAtLeast(0),
                assignedBy = MadsAgentId.PROJECT_MANAGER,
            )
        } catch (t: MadsBudgetExhausted) {
            return failed(request.agent, t.message ?: "MADS budget exhausted")
        }

        val result = try {
            orchestrator.dispatch(assignment, execute)
        } catch (t: CancellationException) {
            throw t
        } catch (t: MadsBudgetExhausted) {
            failed(request.agent, t.message ?: "MADS budget exhausted")
        }
        synchronized(results) { results += result }
        return result
    }

    fun snapshot(): List<MadsAgentResult> = synchronized(results) { results.toList() }

    fun revisionRounds(): Int = snapshot().maxOfOrNull { it.revisionRound } ?: 0

    private fun failed(agent: MadsAgentId, reason: String): MadsAgentResult = MadsAgentResult(
        agent = agent,
        taskId = "mads-delegate-failed",
        status = MadsAgentResultStatus.FAILED,
        output = reason,
        summaryForPm = "${agent.displayName} was not dispatched: $reason",
    )
}
