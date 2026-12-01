package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.AgentEngine
import com.androidharness.appp.agent.AgentEvent
import com.androidharness.appp.agent.PermissionMode
import com.androidharness.appp.agent.SubagentRuns
import com.androidharness.appp.core.ChatMessage
import com.androidharness.appp.core.Role
import com.androidharness.appp.llm.ProviderConfig
import com.androidharness.appp.llm.RequestOptions
import com.androidharness.appp.llm.StreamEvent
import com.androidharness.appp.workspace.WorkspaceFs

/**
 * Real runtime wiring: MADS assignment -> existing AndroidHarness AgentEngine.
 * No second agent runtime, no hardcoded provider/model. No fake result.
 */
class MadsAgentEngineExecutor(
    private val engine: AgentEngine,
    private val sessionId: String,
    private val workspace: WorkspaceFs,
    private val availableProviders: () -> List<ProviderConfig>,
    private val activeProvider: () -> ProviderConfig?,
    private val parentProvider: () -> ProviderConfig? = activeProvider,
    private val subagentProvider: () -> ProviderConfig? = { null },
    private val apiKeyFor: suspend (ProviderConfig) -> String,
    private val availableModelsByProvider: () -> Map<String, List<String>> = { emptyMap() },
    private val options: RequestOptions = RequestOptions(),
    private val maxContextTokens: Int = 100_000,
    private val maxIterations: Int = 0,
    private val sessionAllowedTools: () -> MutableSet<String> = { mutableSetOf() },
    private val eventSink: suspend (AgentEvent) -> Unit = {},
    private val durableEvent: (suspend (AgentEvent) -> Unit)? = null,
    private val subagentRuns: SubagentRuns? = null,
    private val repoMapEnabled: Boolean = true,
) {
    fun executor(): suspend (MadsAssignment) -> MadsAgentResult = { assignment -> execute(assignment) }

    suspend fun execute(assignment: MadsAssignment): MadsAgentResult {
        val resolution = MadsModelResolver.resolve(
            binding = assignment.modelBinding,
            availableProviders = availableProviders(),
            activeProvider = activeProvider(),
            parentProvider = parentProvider(),
            subagentProvider = subagentProvider(),
            availableModelsByProvider = availableModelsByProvider(),
        )
        if (resolution !is MadsModelResolution.Resolved) {
            val unavailable = resolution as MadsModelResolution.Unavailable
            return MadsAgentResult(
                agent = assignment.agent,
                taskId = assignment.taskId,
                status = MadsAgentResultStatus.FAILED,
                output = unavailable.reason,
                summaryForPm = "MADS model unavailable for ${assignment.agent.displayName}: ${unavailable.reason}",
            )
        }

        val provider = resolution.provider
        val apiKey = apiKeyFor(provider)
        val prompt = buildString {
            appendLine(assignment.instructions)
            if (assignment.contextSummary.isNotBlank()) appendLine("\nContext:\n${assignment.contextSummary}")
            appendLine("\nMADS agent: ${assignment.agent.displayName}. Role: ${assignment.agent.role.name}.")
            appendLine("Only report work/results/status/artifacts. No hidden chain-of-thought. PM is the only user-facing agent.")
            if (assignment.agent == MadsAgentId.CODE_REVIEWER) appendLine("Return explicit PASS or FAIL with concrete reasons.")
        }

        val streamed = StringBuilder()
        var finalAnswer: String? = null
        var failed: String? = null
        var usage: StreamEvent.Usage? = null
        val artifacts = linkedSetOf<String>()

        try {
            engine.run(
                sessionId = sessionId,
                turnId = "${assignment.taskId}-${assignment.agent.name.lowercase()}",
                config = provider,
                apiKey = apiKey,
                history = listOf(ChatMessage(role = Role.USER, text = prompt)),
                permissionMode = { assignment.permissionMode },
                sessionAllowedTools = sessionAllowedTools(),
                workspace = workspace,
                options = options.copy(cacheKey = "$sessionId:${assignment.taskId}"),
                maxContextTokens = maxContextTokens,
                mode = assignment.agentMode,
                maxIterations = maxIterations,
                durableEvent = durableEvent,
                subagentRuns = subagentRuns,
                repoMapEnabled = repoMapEnabled,
            ).collect { event ->
                eventSink(event)
                when (event) {
                    is AgentEvent.Text -> streamed.append(event.delta)
                    is AgentEvent.AssistantCommitted -> finalAnswer = event.message.text
                    is AgentEvent.ToolMessageCommitted -> Unit
                    is AgentEvent.SubagentMessageCommitted -> Unit
                    is AgentEvent.Usage -> usage = StreamEvent.Usage(
                        inputTokens = event.inputTokens,
                        outputTokens = event.outputTokens,
                        cachedInputTokens = event.cachedInputTokens,
                        cacheWriteTokens = event.cacheWriteTokens,
                        cacheReported = event.cacheReported,
                        reasoningTokens = event.reasoningTokens,
                    )
                    is AgentEvent.Error -> failed = event.message
                    is AgentEvent.FileEdited -> artifacts += event.relPath
                    else -> Unit
                }
            }
        } catch (t: kotlinx.coroutines.CancellationException) {
            throw t
        } catch (t: Throwable) {
            failed = t.message ?: t::class.simpleName.orEmpty()
        }

        val output = finalAnswer?.takeIf { it.isNotBlank() } ?: streamed.toString().trim()
        val error = failed
        val baseStatus = when {
            error != null -> MadsAgentResultStatus.FAILED
            output.isBlank() -> MadsAgentResultStatus.FAILED
            else -> MadsAgentResultStatus.COMPLETED
        }
        val result = MadsAgentResult(
            agent = assignment.agent,
            taskId = assignment.taskId,
            status = baseStatus,
            output = if (output.isBlank()) error.orEmpty() else output,
            summaryForPm = (if (error != null) error else output.take(2000)).ifBlank { "No output" },
            artifacts = artifacts.toList(),
            usage = usage,
        )

        // Reviewer must explicitly PASS/FAIL; no hidden chain-of-thought. COMPLETED without verdict is not PASS.
        return if (assignment.agent == MadsAgentId.CODE_REVIEWER) {
            val normalized = when {
                result.output.contains("PASS", ignoreCase = true) && !result.output.contains("FAIL", ignoreCase = true) ->
                    result.copy(status = MadsAgentResultStatus.PASS)
                result.output.contains("FAIL", ignoreCase = true) -> result.copy(status = MadsAgentResultStatus.FAIL)
                else -> result.copy(status = MadsAgentResultStatus.COMPLETED)
            }
            val verdict = MadsReviewer.verdictFor(normalized)
            normalized.copy(
                status = if (verdict.passed) MadsAgentResultStatus.PASS else MadsAgentResultStatus.FAIL,
                summaryForPm = verdict.reasons.joinToString("\n").ifBlank { normalized.summaryForPm },
            )
        } else result
    }
}
