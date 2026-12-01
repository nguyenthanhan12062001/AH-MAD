package com.androidharness.appp.agent.mads

import com.androidharness.appp.AppContainer
import com.androidharness.appp.agent.AgentMode
import com.androidharness.appp.agent.AgentEvent
import com.androidharness.appp.agent.PermissionMode
import com.androidharness.appp.agent.ThinkingLevel
import com.androidharness.appp.core.ChatMessage
import com.androidharness.appp.core.ImageRef
import com.androidharness.appp.core.Role
import com.androidharness.appp.llm.ProviderConfig
import com.androidharness.appp.llm.RequestOptions
import com.androidharness.appp.llm.effectiveApiKey
import com.androidharness.appp.workspace.WorkspaceFs
import kotlinx.coroutines.flow.first

/**
 * Entry point for one AH-MADS chat turn.
 *
 * It reuses the existing ProviderRepository/ModelCatalog, AgentEngine,
 * SubagentRuns, workspace, permission mode and chat history. Only the
 * orchestration layer is new. The Project Manager writes the final answer.
 */
class MadsChatController(
    private val container: AppContainer,
    private val activityManager: MadsAgentActivityManager,
) {
    suspend fun runReviewed(
        sessionId: String,
        text: String,
        imageRefs: List<ImageRef> = emptyList(),
        workspace: WorkspaceFs,
        activeProvider: ProviderConfig,
        activeApiKey: String,
        subagentProvider: ProviderConfig? = null,
        subagentApiKey: String? = null,
        permissionMode: PermissionMode,
        mode: AgentMode,
        maxOutputTokens: Int,
        maxContextTokens: Int,
        thinking: ThinkingLevel,
        maxIterations: Int,
        madsSettings: MadsMultiAgentSettings,
        declaredPaths: List<String> = emptyList(),
        turnId: String = container.runManager.newExternalTurnId(),
    ): MadsReviewedExecutionResult? {
        val providers = container.providers.providers.first()
        val catalogs = container.providers.catalogs.first()
        val availableModelsByProvider = catalogs.mapValues { (_, entries) -> entries.map { it.id } }

        val registry = MadsAgentRegistry.fromSettings(madsSettings)
        val budget = MadsAgentBudgetManager(settings = madsSettings.tokenBudget)
        // The chat shows one approval/question prompt at a time, so agents run one
        // at a time when the app permission mode can ask. Full auto keeps the
        // configured parallelism.
        val needsPrompts = permissionMode == PermissionMode.CONFIRM_ALL ||
            permissionMode == PermissionMode.CONFIRM_RISKY
        val runtime = MadsAgentRuntime(if (needsPrompts) 1 else madsSettings.effectiveConcurrency)
        val sessionTools = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val coordinator = MadsWorkspaceCoordinator()
        val orchestrator = MadsAgentOrchestrator(
            registry = registry,
            activity = activityManager,
            budget = budget,
            runtime = runtime,
            workspaceCoordinator = coordinator,
            workspace = workspace,
        )
        val pm = MadsProjectManager(orchestrator)
        val executor = MadsAgentEngineExecutor(
            engine = container.engine,
            sessionId = sessionId,
            workspace = workspace,
            imageRefs = imageRefs,
            availableProviders = { providers },
            activeProvider = { activeProvider },
            parentProvider = { activeProvider },
            subagentProvider = { subagentProvider },
            availableModelsByProvider = { availableModelsByProvider },
            apiKeyFor = { provider ->
                when {
                    provider.id == activeProvider.id -> activeApiKey
                    subagentProvider != null && provider.id == subagentProvider.id ->
                        subagentApiKey ?: provider.effectiveApiKey(container.providers.apiKey(provider.id))
                    provider.id == com.androidharness.appp.llm.HarnessProvider.ID ->
                        container.providers.harnessApiKey(providers)
                    else -> provider.effectiveApiKey(container.providers.apiKey(provider.id))
                }
            },
            options = RequestOptions(
                maxOutputTokens = maxOutputTokens,
                thinking = thinking,
                modelCatalogs = catalogs,
            ),
            maxContextTokens = maxContextTokens,
            maxIterations = maxIterations,
            sessionAllowedTools = { sessionTools },
            eventSink = { event ->
                // Usage feeds the existing ledger; approvals/questions/environment
                // prompts and file edits reuse the normal RunManager UI. Agent text
                // stays out of the main transcript; PM writes the final answer.
                when (event) {
                    is AgentEvent.Usage,
                    is AgentEvent.ApprovalNeeded,
                    is AgentEvent.QuestionNeeded,
                    is AgentEvent.EnvironmentNeeded,
                    is AgentEvent.FileEdited,
                    -> runCatching { container.runManager.emitAgentEvent(sessionId, event, turnId) }
                    else -> Unit
                }
            },
            durableEvent = null,
            subagentRuns = container.runManager.subagents,
            repoMapEnabled = true,
            registry = registry,
            activity = activityManager,
            workspaceCoordinator = coordinator,
        ).executor()

        activityManager.begin(sessionId)
        container.sessions.addMessage(
            sessionId,
            ChatMessage(role = Role.USER, text = text, images = imageRefs),
            turnId,
        )

        val request = MadsPmRequest(
            id = sessionId,
            text = text,
            title = text.trim().take(80),
            permissionMode = permissionMode,
            agentMode = mode,
            declaredPaths = declaredPaths,
        )

        val reviewed = try {
            kotlinx.coroutines.coroutineScope {
                // MADS events also flow through the existing agent event system:
                // the chat panel reads MadsAgentEvent directly, while this bridge
                // keeps RunManager's live state / persisted subagent ledger in sync.
                val bridge = MadsAgentEventBridge.launch(
                    scope = this,
                    activityManager = activityManager,
                    eventSink = { event -> runCatching { container.runManager.emitAgentEvent(sessionId, event, turnId) } },
                    sessionId = sessionId,
                    taskToolCallId = "mads-$turnId",
                    subagentRuns = container.runManager.subagents,
                )
                try {
                    pm.runReviewed(
                        request = request,
                        pmExecutor = executor,
                        executor = executor,
                    )
                } finally {
                    bridge.cancel()
                }
            }
        } catch (t: kotlinx.coroutines.CancellationException) {
            activityManager.reset()
            throw t
        } catch (t: Throwable) {
            activityManager.reset()
            val message = t.message ?: t::class.simpleName.orEmpty()
            container.sessions.addMessage(
                sessionId,
                ChatMessage(role = Role.ASSISTANT, text = "AH-MADS stopped: $message"),
                turnId,
            )
            return null
        } finally {
            activityManager.end(sessionId)
        }

        val answer = reviewed.execution.summaryForUser.ifBlank {
            reviewed.execution.report.summaryText().ifBlank { "AH-MADS finished without a result." }
        }
        container.sessions.addMessage(
            sessionId,
            ChatMessage(role = Role.ASSISTANT, text = answer),
            turnId,
        )

        // Persist orchestration state through the existing task-control store.
        runCatching {
            MadsRecovery(
                taskControlStore = container.runManager.controls,
                checkpointStore = container.checkpoints,
                subagentRuns = container.runManager.subagents,
            ).save(
                MadsRecovery.snapshotFor(
                    plan = reviewed.execution.plan,
                    results = reviewed.execution.results,
                    verdict = reviewed.verdict,
                    revisionRound = reviewed.revisionRound,
                    stoppedReason = reviewed.stoppedReason,
                    phase = "completed",
                ),
            )
        }
        return reviewed
    }
}
