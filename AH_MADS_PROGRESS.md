# AH-MADS progress

## Constraints
- Base: AndroidHarness 4.1 clone at `/sdcard/codeonthegoprojects/chatbot/AndroidHarness`, HEAD `2fa9aa7f`.
- Package renamed from `com.androidharness.app` to `com.androidharness.appp` across all source sets, AIDL, Gradle `namespace`/`applicationId`, manifests, scripts and tests; source directories moved accordingly.
- Build/module structure preserved: `:app`, `:local_gpu`, existing source sets, build types, NDK/CMake, SDK levels, versions and dependencies unchanged. No new module, no dependency upgrade.
- **No APK build.** Verification is static inspection/grep only.
- AH-MADS is additive: one `agent/mads/` package plus small wiring edits. No second transport, provider registry, token ledger, permission system, checkpoint store or chat screen.

## Implemented phases

### Phase 1 – Agent core (20 files in `app/src/main/java/com/androidharness/appp/agent/mads/`)
- `MadsAgent.kt`: five identities (PM, Analyst, Architect, Developer, Code Reviewer), roles, responsibilities, per-agent system instructions, model binding, permissions. Every agent keeps `USE_TOOLS`; only PM gets `TALK_TO_USER`/`ORCHESTRATE`.
- `MadsAgentRegistry.kt`, `MadsAgentRouter.kt`, `MadsAgentPermissionManager.kt`, `MadsAgentActivityManager.kt`, `MadsAgentRuntime.kt`.
- `MadsMultiAgentSettings.kt`: enable flags, per-agent provider/model bindings, token budgets, resource mode, concurrency cap. No provider/model id is hardcoded.
- `MadsModelResolver.kt`: resolves bindings through `ProviderRepository`/`SubagentModels`, fallback `NONE/FOLLOW_ACTIVE/FOLLOW_PARENT/FOLLOW_SUBAGENT`; unavailable requested models are reported, not silently swapped.

### Phase 2 – PM orchestration
- `MadsProjectManager.kt`: request analysis, Lightweight vs Orchestration, minimal task graph, capability checks, dependency-aware batches, failures captured as `FAILED`, PM-only final answer, deterministic fallback report.
- `MadsAgentOrchestrator.kt`: assignment, budget checks, per-path workspace leases, concurrency gate, failure isolation, `MadsBudgetExhausted`/cancellation propagation.
- `MadsAgentCommunication.kt`: `call_agent`, `consult_agent`, `handoff_agent`, `request_revision`, `get_agent_status`.

### Phase 3 – Real runtime wiring
- `MadsAgentEngineExecutor.kt`: one `MadsAssignment` -> existing `AgentEngine.run`; per-agent context (task brief only), own turn id and cache key, `PermissionMode`, `WorkspaceFs`, `SubagentRuns`, `RequestOptions`, `StreamEvent.Usage`, `FileEdited`, `ToolStarted`, approvals/questions/environment events. Reviewer status comes only from an explicit public verdict.
- `MadsAgentEventBridge.kt`: maps `MadsAgentEvent` to existing `AgentEvent.SubagentStep`/`SubagentPreview`, redacts secrets, reuses `SubagentRuns.record`.
- `HarnessApp.kt`: app-wide `madsActivityManager`.
- `RunManager.kt`: `emitAgentEvent(...)`, `startExternalRun(...)`, `newExternalTurnId()`; `TaskRecord.madsSnapshot`.
- `ChatViewModel.kt`: fresh Code-mode sends use `MadsChatController` when MADS is enabled; all other paths keep the original `RunManager.startRun`.

### Phase 4 – UI inside the existing chat
- `MadsAgentActivityPresentation.kt` + `MadsAgentActivityPanel.kt`: real statuses, tasks, tools, internal communication, handoffs, result->PM, reviewer/revision state and overall progress. No chain-of-thought and no invented progress.
- `ChatScreen.kt`: optional `madsActivityManager`, collects state/events, scopes panel to the owning session and the live turn; clears stale panel on a later normal run.
- `ChatActivity.kt`: optional `madsActivityUi` slot inside the existing activity disclosure; early return updated. No separate multi-agent screen.

### Phase 5 – Settings
- `MadsMultiAgentSettingsSection.kt`: one additive group on `SettingsPage.SUBAGENT`; enable/disable each agent, per-agent provider/model through the existing `ModelOverrideSection`/`ModelPickerSheet`, token budget chips + CUSTOM fields, resource mode and concurrency cap.
- `SubagentModelSection.kt`: `ModelOverrideSection.title` widened to `Any` so non-string titles render; existing callers unchanged.
- `SettingsRepository.kt`: `AppSettings.madsMultiAgentSettings`, `Keys.MADS_MULTI_AGENT_SETTINGS`, DataStore decode/encode and setters.
- `SettingsSearchCatalog.kt`, `SettingsNavigation.kt`, `values*/strings.xml` (22 locales, key-set parity preserved).

### Phase 6 – Token optimization and workspace safety
- `MadsAgentBudgetManager.kt`: shared total stays in `TaskBudget`; per-agent attribution, model-call/round/revision counters, `canAfford`, `MadsBudgetExhausted`.
- `MadsContextOptimizer.kt`, `MadsModelCostPolicy.kt`: pruned handoffs, reused results, no full history; cheapest-first ranking via existing `ModelPrices`.
- `MadsWorkspaceCoordinator.kt`: per-path write leases (not whole-workspace), bounded wait/queue, real `FileEdited` writes claimed lazily, post-run baseline verification, conflict reporting, release/cleanup.

### Phase 7 – Reviewer and recovery
- `MadsReviewer.kt`: explicit `PASS/FAIL/NEEDS REVISION/UNVERIFIED` with public reasons; missing verdict is never a silent PASS.
- `MadsProjectManager.runReviewed`: reviewer -> `request_revision` -> Developer fix -> re-review, bounded by `maxRevisionRounds` and shared budget; PM synthesis last.
- `MadsRecovery.kt`: snapshots through existing `TaskControlStore`; completed tasks are not repeated; file checkpoint snapshot/rewind and `SubagentRuns.pending/acknowledge` adapters.

## Repo reference cleanup (outside AH-MADS)
- C++/native sources (`*.cpp`, `*.h`, `CMakeLists.txt`, `*.cmake`, `*.mk`) contain no `com.androidharness.app` reference.
- Fixed the last stale path in `app/src/test/java/com/androidharness/appp/ui/learn/LearnCatalogTest.kt`: `src/main/java/com/androidharness/app` -> `src/main/java/com/androidharness/appp`.
- `.github/workflows/gpu-runtime.yml` and `.github/workflows/nightly.yml`: all GPU publish steps now use `gh ... --repo nguyenthanhan12062001/AH-GPU-Runtime` (the `[HOST/]OWNER/REPO` form accepted by `gh`, from `https://github.com/nguyenthanhan12062001/AH-GPU-Runtime`). `.github/workflows/pr-build.yml` has no publish step.
- The same new repo URL now replaces every old `Sanuu7/AH-GPU-Runtime` reference in this project: `GpuDownloadWorker.kt` (`RELEASE`), `LocalGpuSupportCard.kt` (repository link) and `local_gpu_runtime_repository` in all 16 `values*/ui_strings.xml` locales. No old reference remains outside `repowiki/`.

## Audit fixes applied (source only)
- `app/src/main/cpp/*.cpp`: 19 JNI symbols renamed `Java_com_androidharness_app_` -> `Java_com_androidharness_appp_`.
- `scripts/release-smoke/ReleaseProbe.java` + `run.sh`: `generateChat` signature aligned (13 args), temp cleanup trap, quoted device command, native libs extracted from APK.
- `MadsAgentBudgetManager.reserveModelCall`: atomic model-call reservation; removed post-run `recordModelCall`.
- `MadsAgentActivityManager`: per-run ownership (`begin`/`end`/`canBegin`); `ChatViewModel` blocks MADS when another session owns the manager; `MadsChatController` always ends its run.
- `MadsRecovery`: completed MADS task saved as `idle`, not `paused`.
- Wired `MadsAgentCommunication`, `MadsAgentEventBridge`, `MadsModelCostPolicy` into PM/controller/executor; fixed stale settings snapshot in settings UI.
- `BuildConfig.HAS_NATIVE` gate for builds without the pinned NDK; no-op `prepareGpuRuntime*` tasks for `local_gpu`.
- `pty.cpp`: `sigaction` and pre-fork fd collection; `adb_pairing.cpp`: null checks, bounded vectors, exact key copy; pairing client always destroys native context.
- GPU manifest revision now matched as a JSON value; CI `contents: read` on both publishing workflows; exported test fixture provider protected by signature permission.
- MADS settings literals moved to `values*/strings.xml` (all 22 locales); shell scripts pass `sh -n`/`bash -n`, `git diff --check` clean.

## Static verification performed
- `git diff --check` clean; all 22 `values*/strings.xml` parse as XML and contain the new settings key exactly once.
- Grep checks: no remaining `com.androidharness.app` references outside `repowiki/`; all `Mads*` symbols used in new code are declared; existing APIs used with verified signatures (`AgentEngine.run`, `RequestOptions`, `TaskBudget.add`, `WorkspaceFs.FsNode.readText`, `SubagentModels.match`, `ModelPrices.estimate`, `ChatMessage`, `TaskRecord`, `CheckpointStore.RewindResult`, `SettingsRepository`).
- Compose `FlowRow` use marked `@OptIn(ExperimentalLayoutApi::class)`; reviewer/status/communication `when` branches are exhaustive.
- No Kotlin compile, unit test, or APK build was run in this environment.
