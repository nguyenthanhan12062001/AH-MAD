package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.AgentEngine
import com.androidharness.appp.agent.AgentEvent
import com.androidharness.appp.agent.SubagentRuns
import com.androidharness.appp.core.ChatMessage
import com.androidharness.appp.core.ImageRef
import com.androidharness.appp.core.Role
import com.androidharness.appp.llm.ProviderConfig
import com.androidharness.appp.llm.RequestOptions
import com.androidharness.appp.llm.StreamEvent
import com.androidharness.appp.workspace.WorkspaceFs
import kotlinx.coroutines.flow.collect

/**
 * Real runtime wiring: one MADS assignment -> the existing AndroidHarness
 * [AgentEngine]. There is no second agent runtime and no hardcoded provider or
 * model: the agent's binding is resolved through ProviderRepository, and every
 * tool call still passes the app permission system.
 *
 * Each agent gets its own context: one task brief as history, its own cache
 * key and its own turn id. The full chat transcript is never forwarded.
 */
class MadsAgentEngineExecutor(
    private val engine: AgentEngine,
    private val sessionId: String,
    private val workspace: WorkspaceFs,
    private val imageRefs: List<ImageRef> = emptyList(),
    private val availableProviders: () -> List<ProviderConfig>,
    private val activeProvider: () -> ProviderConfig?,
    private val parentProvider: () -> ProviderConfig? = activeProvider,
    private val subagentProvider: () -> ProviderConfig? = { null },
    private val availableModelsByProvider: () -> Map<String, List<String>> = { emptyMap() },
    private val apiKeyFor: suspend (ProviderConfig) -> String,
    private val options: RequestOptions = RequestOptions(),
    private val maxContextTokens: Int = 100_000,
    private val maxIterations: Int = 0,
    private val sessionAllowedTools: () -> MutableSet<String> = { mutableSetOf() },
    private val eventSink: suspend (AgentEvent) -> Unit = {},
    private val durableEvent: (suspend (AgentEvent) -> Unit)? = null,
    private val subagentRuns: SubagentRuns? = null,
    private val repoMapEnabled: Boolean = true,
    private val registry: MadsAgentRegistry = MadsAgentRegistry.Default,
    private val activity: MadsAgentActivityManager? = null,
    private val workspaceCoordinator: MadsWorkspaceCoordinator? = null,
    /** PM-only tool handler; worker assignments never receive it. */
    private val delegate: MadsDelegateHandler? = null,
) {
    fun executor(): suspend (MadsAssignment) -> MadsAgentResult = { assignment -> execute(assignment) }

    /** Tool activity keeps the real agent identity (PM / worker) instead of a generic label. */
    private suspend fun forward(event: AgentEvent, assignment: MadsAssignment) = when (event) {
        is AgentEvent.ToolStarted -> eventSink(event.copy(actor = assignment.agent.displayName))
        is AgentEvent.ToolFinished -> eventSink(event.copy(actor = assignment.agent.displayName))
        else -> eventSink(event)
    }

    suspend fun execute(assignment: MadsAssignment): MadsAgentResult {
        val descriptor = registry.require(assignment.agent)
        val resolution = MadsModelResolver.resolve(
            binding = assignment.modelBinding,
            availableProviders = MadsModelCostPolicy.cheapestFirst(availableProviders()),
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
                revisionRound = assignment.revisionRound,
            )
        }

        val provider = resolution.provider
        val apiKey = apiKeyFor(provider)
        val prompt = buildPrompt(assignment)

        val streamed = StringBuilder()
        var finalAnswer: String? = null
        var failed: String? = null
        var usage: StreamEvent.Usage? = null
        val artifacts = linkedSetOf<String>()
        val conflicts = mutableListOf<MadsWorkspaceConflict>()

        try {
            engine.run(
                sessionId = sessionId,
                turnId = "${assignment.taskId}-${assignment.agent.name.lowercase()}",
                config = provider,
                apiKey = apiKey,
                history = listOf(ChatMessage(role = Role.USER, text = prompt, images = imageRefs)),
                permissionMode = { assignment.permissionMode },
                sessionAllowedTools = sessionAllowedTools(),
                workspace = workspace,
                options = options.copy(cacheKey = "$sessionId:${assignment.taskId}"),
                maxContextTokens = maxContextTokens,
                mode = assignment.agentMode,
                maxIterations = maxIterations,
                pinnedInstructions = descriptor.effectiveInstruction,
                durableEvent = durableEvent,
                subagentRuns = subagentRuns,
                repoMapEnabled = repoMapEnabled,
                extraTools = if (assignment.agent == MadsAgentId.PROJECT_MANAGER && delegate != null) {
                    listOf(MadsAgentTool(delegate))
                } else emptyList(),
            ).collect { event ->
                forward(event, assignment)
                when (event) {
                    is AgentEvent.Text -> streamed.append(event.delta)
                    is AgentEvent.AssistantCommitted -> finalAnswer = event.message.text
                    is AgentEvent.Usage -> {
                        val prev = usage
                        usage = StreamEvent.Usage(
                            inputTokens = (prev?.inputTokens ?: 0) + event.inputTokens,
                            outputTokens = (prev?.outputTokens ?: 0) + event.outputTokens,
                            cachedInputTokens = (prev?.cachedInputTokens ?: 0) + event.cachedInputTokens,
                            cacheWriteTokens = (prev?.cacheWriteTokens ?: 0) + event.cacheWriteTokens,
                            cacheReported = event.cacheReported,
                            reasoningTokens = event.reasoningTokens,
                        )
                    }
                    is AgentEvent.ToolStarted -> {
                        activity?.update(
                            assignment.agent,
                            MadsActivityStatus.RUNNING,
                            assignment.taskId,
                            assignment.title,
                            toolName = event.call.name,
                        )
                        activity?.emitToolActivity(assignment.agent, assignment.taskId, event.call.name)
                    }
                    is AgentEvent.Error -> failed = event.message
                    is AgentEvent.FileEdited -> {
                        artifacts += event.relPath
                        val coordinator = workspaceCoordinator
                        if (coordinator != null) {
                            val allowed = coordinator.noteEdit(
                                assignment.agent, assignment.taskId, event.relPath, workspace,
                            )
                            if (!allowed) {
                                val holder = coordinator.activeOwner(event.relPath)
                                    ?: MadsLeaseRef(assignment.agent, assignment.taskId)
                                conflicts += MadsWorkspaceConflict(
                                    path = event.relPath,
                                    holder = holder,
                                    requester = MadsLeaseRef(assignment.agent, assignment.taskId),
                                    detail = "Another agent is editing this file; this write may conflict",
                                    detectedAtMs = System.currentTimeMillis(),
                                )
                            }
                        }
                    }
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
            conflicts = conflicts.toList(),
            revisionRound = assignment.revisionRound,
            usage = usage,
            model = resolution.modelId,
        )

        // Reviewer status comes only from its explicit public verdict.
        return if (assignment.agent == MadsAgentId.CODE_REVIEWER) {
            val verdict = MadsReviewer.parseVerdict(result.output) ?: MadsReviewStatus.UNVERIFIED
            result.copy(
                status = when (verdict) {
                    MadsReviewStatus.PASS -> MadsAgentResultStatus.PASS
                    MadsReviewStatus.FAIL -> MadsAgentResultStatus.FAIL
                    MadsReviewStatus.NEEDS_REVISION -> MadsAgentResultStatus.NEEDS_REVISION
                    MadsReviewStatus.UNVERIFIED -> MadsAgentResultStatus.UNVERIFIED
                },
            )
        } else {
            result
        }
    }

    private fun buildPrompt(assignment: MadsAssignment): String = buildString {
        if (assignment.naturalChat && assignment.agent == MadsAgentId.PROJECT_MANAGER) {
            appendLine("You are the Project Manager of AH-MADS, the only agent that answers the user.")
            appendLine("Do not claim to be AndroidHarness or a generic assistant.")
            if (assignment.contextSummary.isNotBlank()) {
                appendLine("Recent conversation (context only; current user message wins):")
                appendLine(assignment.contextSummary)
                appendLine()
            }
            appendLine(assignment.instructions.trim())
            appendLine()
            appendLine("Answer the user naturally in their language. For simple conversation/no real task, just reply; do not call agents or force a report. For actual work, analyse first, then delegate only if it adds value. When asked who you are, identify yourself as the AH-MADS Project Manager; do not claim to be a different assistant. Do not reveal private chain-of-thought.")
            return@buildString
        }
        appendLine("MADS task: ${assignment.title}")
        appendLine("You are ${assignment.agent.displayName} (${assignment.agent.role.name}).")
        appendLine()
        appendLine(assignment.instructions.trim())
        if (assignment.contextSummary.isNotBlank()) {
            appendLine()
            appendLine("Context (pruned; do not ask for the full chat history):")
            appendLine(assignment.contextSummary)
        }
        appendLine()
        appendLine("Rules: use the real AndroidHarness tools you are permitted to use; stay inside the assigned scope;")
        appendLine("report work, results, status and affected files only. Do not reveal private chain-of-thought.")
        if (assignment.agent == MadsAgentId.PROJECT_MANAGER) {
            appendLine("You are the Project Manager: answer the user directly and concretely.")
        } else {
            appendLine("Only the Project Manager answers the user; your output goes back to PM.")
        }
        if (assignment.agent == MadsAgentId.CODE_REVIEWER) {
            appendLine("Return exactly one verdict line: PASS, FAIL, NEEDS REVISION or UNVERIFIED.")
        }
        if (assignment.revisionRound > 0) {
            appendLine("This is revision round ${assignment.revisionRound}; fix only the requested changes.")
        }
    }
}
