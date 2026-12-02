package com.androidharness.appp.agent.mads

import com.androidharness.appp.AppContainer
import com.androidharness.appp.agent.AgentMode
import com.androidharness.appp.agent.AgentEvent
import com.androidharness.appp.agent.PermissionMode
import com.androidharness.appp.agent.ThinkingLevel
import com.androidharness.appp.core.ChatMessage
import com.androidharness.appp.core.GenerationMetadata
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

        // The auto router is a virtual entry: resolve it once so every agent
        // (and the PM's final answer) runs on a real free provider.
        val router = com.androidharness.appp.llm.FreePresets.isAutoRouter(activeProvider)
        val routed = if (router) com.androidharness.appp.llm.FreePresets.autoRoutes(providers).firstOrNull() else null
        if (router && routed == null) {
            container.sessions.addMessage(
                sessionId,
                ChatMessage(role = Role.ASSISTANT, text = "Auto Free Router needs a connected free provider. Add one in Providers."),
                turnId,
            )
            return null
        }
        val primaryProvider = routed ?: activeProvider
        val primaryApiKey = when {
            routed == null -> activeApiKey
            routed.id == com.androidharness.appp.llm.HarnessProvider.ID -> container.providers.harnessApiKey(providers)
            else -> routed.effectiveApiKey(container.providers.apiKey(routed.id))
        }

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
        lateinit var delegation: MadsDelegation
        val delegate: MadsDelegateHandler = { request -> delegation.handle(request) }
        val engineExecutor = MadsAgentEngineExecutor(
            engine = container.engine,
            sessionId = sessionId,
            workspace = workspace,
            imageRefs = imageRefs,
            availableProviders = { providers.filterNot { com.androidharness.appp.llm.FreePresets.isAutoRouter(it) } },
            activeProvider = { primaryProvider },
            parentProvider = { primaryProvider },
            subagentProvider = { subagentProvider },
            availableModelsByProvider = { availableModelsByProvider },
            apiKeyFor = { provider ->
                when {
                    provider.id == primaryProvider.id -> primaryApiKey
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
            delegate = delegate,
        )
        val executor = engineExecutor.executor()
        delegation = MadsDelegation(
            orchestrator = orchestrator,
            execute = executor,
            permissionMode = permissionMode,
            agentMode = mode,
            declaredPaths = declaredPaths,
        )

        val prior = try {
            container.sessions.historyFor(sessionId)
        } catch (t: kotlinx.coroutines.CancellationException) {
            throw t
        } catch (_: Exception) {
            null
        }
        val contextSummary = madsChatContext(prior?.first.orEmpty(), prior?.second.orEmpty())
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
            contextSummary = contextSummary,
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
                        modelDriven = true,
                        workerResults = delegation::snapshot,
                        revisionRounds = delegation::revisionRounds,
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
        val generation = GenerationMetadata(
            model = reviewed.execution.finalModel.takeIf { it.isNotBlank() } ?: primaryProvider.model,
            agent = reviewed.execution.finalAgent?.displayName,
        )
        container.sessions.addMessage(
            sessionId,
            ChatMessage(role = Role.ASSISTANT, text = answer, generation = generation),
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

    /** Compact recent chat for PM; not full transcript forwarding to every worker. */
    private fun madsChatContext(compactionSummary: String, messages: List<ChatMessage>): String {
        val lines = buildList {
            if (compactionSummary.isNotBlank()) add("Summary: ${compactionSummary.take(1_500)}")
            messages
                .filterNot { it.role == Role.SYSTEM || it.isError || it.text.isBlank() }
                .takeLast(12)
                .forEach { message ->
                    val role = if (message.role == Role.ASSISTANT) "Assistant" else "User"
                    add("$role: ${message.text.take(1_200)}")
                }
        }
        return MadsContextOptimizer.pruneContext(lines.joinToString("\n"), 4_000)
    }
}
