# AH-MADS progress

## Constraints
- Base: AndroidHarness 4.1 workspace `/sdcard/codeonthegoprojects/fixloi`, branch `main`, HEAD `2fa9aa7f`.
- Package name changed: `com.androidharness.app` → `com.androidharness.appp` (code, manifest, resources references, Gradle namespace/applicationId, tests, AIDL, scripts; source dirs renamed). No old `com.androidharness.app` remains.
- **Build & module structure preserved**: `:app`, `:local_gpu`, existing source sets/build types/`distribution`, NDK/CMake, Gradle plugins/toolchain, `minSdk`/`targetSdk`/`compileSdk`, versions unchanged. No new dependency. **No build APK**.
- Reuse existing AndroidHarness systems; AH-MADS additive package only. No second provider/model transport, no second token ledger, no second permission system, no second UI chat.

## Phase status
- [x] **Khảo sát trước Phase 1**: AgentEngine/SubagentRuns/Event/TaskBudget local; Settings/Provider/Permission/Checkpoint local source checked. (One remote subagent failed `Free usage limit reached`, not counted.)
- [x] **Đổi package name**: `com.androidharness.appp`.
- [x] **Phase 1 – Nền tảng Agent core** (foundation added; runtime wiring/settings/UI intentionally deferred to later phases):
  - [x] Agent Identity: `MadsAgentId`, `MadsAgentRole`, `MadsAgentDescriptor`, responsibilities.
  - [x] 5 agents: Project Manager, Analyst, Architect, Developer, Code Reviewer.
  - [x] Model binding slots (`MadsModelBinding`, `modelBindingKey`) **không hardcode model/endpoint/provider**; `MadsModelResolver` dùng ProviderConfig/SubagentModels + fallback + notifyPm.
  - [x] Agent Registry: `MadsAgentRegistry`, directory, known agents/roles/status.
  - [x] Agent Router: `MadsAgentRouter`, Lightweight vs Orchestration, minimal helpers, no call-all.
  - [x] Agent Orchestrator: `MadsAgentOrchestrator`, injected executor, assignments, dispatch, no fake progress; reuses existing `TaskBudget`.
  - [x] Agent Permission Manager: `MadsAgentPermissionManager`, narrows existing `PermissionMode`/`AgentMode`; only PM talks user/orchestrates; read/write/edit/delete mapping; app approval preserved.
  - [x] Agent Activity Manager: `MadsAgentActivityManager`, WAITING/RUNNING/COMPLETED/FAILED, task ids, `StateFlow`, events.
  - [x] Agent Budget Manager: `MadsAgentBudgetManager`, shared `TaskBudget`; no duplicate accounting.
  - [x] Internal communication names: `call_agent`, `consult_agent`, `handoff_agent`, `request_revision`, `get_agent_status`; PM-only user output rule.
  - [x] Package `com.androidharness.appp.agent.mads`.
- [x] **Phase 2 – PM orchestration core** (`MadsProjectManager`): request intent/complexity analysis, Lightweight vs Orchestration, small ordered tasks, agent capability/limit checks, PM-only user output, tracking/results, minimal Reviewer decision, revision request, failure capture/status, PM synthesis/report. Actual model/tool execution remains injected; not yet wired to AndroidHarness `AgentEngine`/`SubagentRuns`.
- [x] **Phase 3 – Agent Communication wiring** (`MadsAgentCommunication`, `MadsAgentEventBridge`): `call_agent`, `consult_agent`, `handoff_agent`, `request_revision`, `get_agent_status`; maps real `MadsAgentEvent` to existing `AgentEvent.SubagentStep`/`SubagentPreview`; reuses `SubagentRuns.record`; redacts secrets; preserves parent/subagent `toolCallId` conventions and `toolCallId == null` filtering; no chain-of-thought/fake events; no separate UI chat.
- [x] **Phase 4 – Multi-Agent Chat UI core** (`MadsAgentActivityPresentation`, `MadsAgentActivityPanel`, `ChatScreen.madsActivityManager`, `ChatActivity.madsActivityUi`): real agent activity in existing main chat; no separate multi-agent screen; original UI preserved; shows active agent, task, internal communication (`call_agent`/`consult_agent`/`handoff_agent`/`request_revision`/`get_agent_status`), handoff content, WAITING/RUNNING/COMPLETED/FAILED, result->PM, Reviewer/revision, overall progress; no chain-of-thought/fake progress; reuses existing chat/components and event/subagent data.
- [x] **Phase 5 – Multi-Agent Settings** (`MadsMultiAgentSettingsSection`, `MadsMultiAgentSettings`, `SettingsRepository` `madsMultiAgentSettings` + `mads_multi_agent_settings`, `MadsAgentRegistry.fromSettings`): single additive `Multi-Agent Settings` group in existing `SettingsScreen`/`SettingsPage.SUBAGENT`; no new settings screen; original structure/order preserved; reuses `ModelOverrideSection` + `ModelPickerSheet` + `ModelCatalog`/ProviderRepository; independent Provider + Model ID per PM/Analyst/Architect/Developer/Reviewer; no hardcoded model/endpoint/provider; persistent DataStore; Token Budget AUTO/LOW/BALANCED/HIGH/CUSTOM + custom total task max, per-agent max, max model calls, max internal rounds, max revision rounds; invalid selected model remains visible/unavailable via existing picker; settings navigation/search entries.
- [x] **Phase 6 – Token Optimization** (`MadsAgentBudgetManager`, `MadsBudgetSnapshot`, `MadsContextOptimizer`, `MadsModelCostPolicy`): shared total via existing `TaskBudget`, no duplicate total ledger; per-agent attribution; PM/agent same budget; `MadsTokenBudgetSettings` runtime; total task max, per-agent max, max model calls, max internal rounds, max revision rounds; PM can inspect remaining before assigning; `checkModelCall`, `recordModelCall`, `recordUsage`, `recordInternalRound`, `recordRevisionRound`, `MadsBudgetExhausted`; actual `StreamEvent.Usage` input+output recorded once; estimated flag supported; context pruning/dedupe/relevant files/snippets/summary; no full history; no unnecessary agents; max rounds; reuse completed results; deterministic/code paths favored; cheap/free model ranking via `ModelPrices`; no hardcoded model/provider.
- [x] **Resume verification**: inspected saved progress + current workspace; `git diff --check`; no old package refs; no build; uncertain source-level outcomes not counted as completed.
- [x] **Runtime wiring**: `MadsAgentEngineExecutor` maps `MadsAssignment` -> existing `AgentEngine.run`, `MadsModelResolver`, provider API key, `WorkspaceFs`, `RequestOptions`, `PermissionMode`, `SubagentRuns`, `durableEvent`, `AgentEvent` -> `MadsAgentResult`, `StreamEvent.Usage`; Reviewer PASS/FAIL; no second runtime; no hardcoded provider/model.
- [x] **Phase 7 – Reviewer & Recovery** (`MadsReviewer`, `MadsReviewVerdict`, `MadsRevision...`, `MadsProjectManager.runReviewed`, `MadsRecovery`): Reviewer explicit PASS/FAIL + reasons; no hidden chain-of-thought; FAIL -> PM `request_revision` -> Developer revision -> Reviewer re-check; revision rounds limited by `MadsTokenBudgetSettings.maxRevisionRounds` + shared `TaskBudget`; no infinite loop; PM synthesis; no fake completion; recovery snapshot (`MadsRecoverySnapshot`, `MadsRecoveredResult`, `MadsRecoveredTask`) saves task phase/current agent/completed results/pending tasks/reviewer status/revision round; no repeat completed; no lost results; reuses `TaskControlStore`, `CheckpointStore`, `SubagentRuns.pending/acknowledge`, `HistoryCompactor`/TaskRecord summary; file checkpoint snapshot/rewind adapters.

## Existing systems to reuse (confirmed in source)
- Agent runtime: `agent/AgentEngine.kt`, `agent/RunManager.kt`, `agent/SubagentRuns.kt`, `agent/SubagentConfiguration.kt`, `agent/SubagentModelResolver.kt`.
- Event/UI: `AgentEvent`, `LiveRunState`, `ChatActivityPresentation`, `ToolCallCard`, `SubagentCard`, `SubagentPagerCard`, `SubagentScreen`; `assistant.toolCallId == parentCallId`, `toolCallId == null` parent convention.
- Budget: `agent/TaskControl.kt` `TaskBudget`, `TaskLimits`, `TaskControlStore`; `agent/HistoryCompactor.kt`.
- Provider/model: `data/ProviderRepository.kt`, `llm/Llm.kt`, `llm/ProviderFactory`, `llm/ModelCatalog`, `llm/FallbackProvider`, `llm/RotatingKeyProvider`, `llm/Subagent...` under agent.
- Settings: `data/SettingsRepository.kt`, `ui/settings/SettingsScreen.kt`, `SubagentSettingsSection.kt`, `SubagentModelSection.kt`, `ui/chat/components/ModelPickerSheet.kt`.
- Permission: `agent/AgentEngine.kt` `PermissionMode`, `AgentMode`, `ApprovalRequest`, `ConfigRunContext`, `ConfigToolPolicy`; file permission must remain existing app behavior.
- Checkpoint: `data/CheckpointStore.kt`, `data/WorkspaceFileHistory`, `RunManager` recovery/resume, `TaskControlStore`.

## Next step
Phase 1 + Phase 2 + Phase 3 + Phase 4 + Phase 5 + Phase 6 + Phase 7 cores are added. Verify source references (no build). Full AH-MADS acceptance requires runtime wiring/tests/build on GitHub, not done here.

## PM report (Phase 7 draft)
- Completed work: `MadsReviewer`, `MadsProjectManager.runReviewed`, `MadsRecovery`.
- Reviewer PASS/FAIL; revision; recovery; no fake completion. No build.

## PM report (Phase 6 draft)
- Completed work: `MadsAgentBudgetManager`, `MadsBudgetSnapshot`, `MadsBudgetExhausted`, `MadsContextOptimizer`, `MadsModelCostPolicy`.
- Runtime enforcement uses saved `MadsTokenBudgetSettings`; no duplicate token total; total stays `TaskBudget`; per-agent attribution + calls/rounds separate.
- PM `budgetSnapshot()`, `setTokenBudget`; `MadsAgentOrchestrator.budgetManager`.
- Context optimized before handoff; no chain-of-thought. No build.

## PM report (Phase 5 draft)
- Completed work: `MadsMultiAgentSettings` + `MadsTokenBudgetSettings`, `SettingsRepository`, `MadsMultiAgentSettingsSection`, `MadsAgentRegistry.fromSettings`.
- One additive `Multi-Agent Settings` group; `SettingsScreen.kt`/`SubagentModelSection.kt` additive; `SettingsNavigation`/`SettingsSearchCatalog`; `strings.xml`.
- Per-agent independent provider/model. Persistence key `mads_multi_agent_settings`. No hardcoded model/provider. Existing model picker reused.
- Token budget saved; runtime enforcement Phase 6. No build.

## PM report (Phase 4 draft)
- Completed work: `MadsAgentActivityPresentation` + `MadsAgentActivityPanel` inside existing `ChatActivity`.
- `ChatScreen` optional `madsActivityManager`; collects real `activities`/`events`; `ChatActivity` receives `madsActivityUi`.
- No new chat screen; no original UI redesign; no `AgentEvent` changes; no fake progress/chain-of-thought.
- Files created: `app/src/main/java/com/androidharness/appp/ui/chat/components/MadsAgentActivityPresentation.kt`, `MadsAgentActivityPanel.kt`; `ChatScreen.kt`/`ChatActivity.kt` additive edits.
- No Multi-Agent Settings yet (Phase 5). No build.

## PM report (Phase 3 draft)
- Completed work: `MadsAgentCommunication` + `MadsAgentEventBridge`.
- Internal actions preserved. Events map to existing `AgentEvent`; `SubagentRuns.record` reused; `SecretRedactor` applied; no `MadsAgentEvent`-only UI; no chain-of-thought.
- No `RunManager` exhaustive-`when` changes needed because no new `AgentEvent` type was added. `toolCallId == null` parent filtering remains intact.
- Files created: `MadsAgentCommunication.kt`, `MadsAgentEventBridge.kt`.
- No UI rendering yet (Phase 4). No build.

## PM report (Phase 2 draft)
- Completed work: `MadsProjectManager`.
- Main changes: PM analysis/workflow, small task breakdown, capability/limit checks, reviewer policy, revision request, failure path, PM report; PM-only user output.
- File created: `app/src/main/java/com/androidharness/appp/agent/mads/MadsProjectManager.kt`.
- No actual agent model call in Phase 2; executor injected. No Reviewer wiring yet. No UI/settings. No token usage recorded yet. No build.
- Remaining: AgentEngine/SubagentRuns wiring, AgentEvent/UI, settings, budget, reviewer/recovery.

## PM report (Phase 1 draft)
- Completed work: package rename + additive `agent/mads` core.
- Agents: PM, Analyst, Architect, Developer, Reviewer model as registry/router/orchestrator/activity.
- Files created under `app/src/main/java/com/androidharness/appp/agent/mads/`: `MadsAgent.kt`, `MadsAgentRegistry.kt`, `MadsAgentPermissionManager.kt`, `MadsAgentActivityManager.kt`, `MadsAgentRouter.kt`, `MadsAgentOrchestrator.kt`, `MadsModelResolver.kt`.
- No source edits inside existing agent/provider/tool classes except package rename. No UI/settings yet. No Reviewer model call. No token usage recorded yet. No build.
- Remaining: wiring, UI events, settings, budget enforcement, reviewer/recovery, defaults seeding from existing catalog, tests/build on GitHub.
