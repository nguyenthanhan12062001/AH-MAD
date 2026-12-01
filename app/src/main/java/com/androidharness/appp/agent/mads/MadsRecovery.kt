package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.PermissionMode
import com.androidharness.appp.agent.SubagentRuns
import com.androidharness.appp.agent.TaskControlStore
import com.androidharness.appp.agent.TaskRecord
import com.androidharness.appp.data.CheckpointStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/** Saved MADS state. Real work and results only; no private chain-of-thought. */
@Serializable
data class MadsRecoverySnapshot(
    val taskId: String,
    val phase: String,
    val title: String = "",
    val currentAgent: String? = null,
    val completedResults: List<MadsRecoveredResult> = emptyList(),
    val pendingTasks: List<MadsRecoveredTask> = emptyList(),
    val reviewerStatus: String? = null,
    val revisionRound: Int = 0,
    val stoppedReason: String? = null,
    val updatedAtMs: Long = 0L,
) {
    val completedTaskIds: Set<String> get() = completedResults.map { it.taskId }.toSet()

    /** Tasks still worth running: never repeat a completed task. */
    fun pendingNotCompleted(): List<MadsRecoveredTask> = pendingTasks.filter { it.id !in completedTaskIds }
}

@Serializable
data class MadsRecoveredResult(
    val agent: String,
    val taskId: String,
    val status: String,
    val output: String,
    val summaryForPm: String,
    val artifacts: List<String> = emptyList(),
    val revisionRound: Int = 0,
) {
    fun toResult(): MadsAgentResult? {
        val id = MadsAgentId.entries.firstOrNull { it.name == agent } ?: return null
        val status = MadsAgentResultStatus.entries.firstOrNull { it.name == status } ?: MadsAgentResultStatus.COMPLETED
        return MadsAgentResult(
            agent = id,
            taskId = taskId,
            status = status,
            output = output,
            summaryForPm = summaryForPm,
            artifacts = artifacts,
            revisionRound = revisionRound,
        )
    }

    companion object {
        fun from(result: MadsAgentResult) = MadsRecoveredResult(
            agent = result.agent.name,
            taskId = result.taskId,
            status = result.status.name,
            output = result.output.take(32_000),
            summaryForPm = result.summaryForPm.take(4_000),
            artifacts = result.artifacts,
            revisionRound = result.revisionRound,
        )
    }
}

@Serializable
data class MadsRecoveredTask(
    val id: String,
    val agent: String,
    val title: String,
    val instructions: String,
    val contextSummary: String = "",
    val permissionMode: String = PermissionMode.CONFIRM_RISKY.name,
    val scopePaths: List<String> = emptyList(),
) {
    fun toPmTask(): MadsPmTask? {
        val agentId = MadsAgentId.entries.firstOrNull { it.name == agent } ?: return null
        val mode = PermissionMode.entries.firstOrNull { it.name == permissionMode } ?: PermissionMode.CONFIRM_RISKY
        return MadsPmTask(
            id = id,
            agent = agentId,
            title = title,
            instructions = instructions,
            contextSummary = contextSummary,
            permissionMode = mode,
            scopePaths = scopePaths,
        )
    }

    companion object {
        fun from(task: MadsPmTask) = MadsRecoveredTask(
            id = task.id,
            agent = task.agent.name,
            title = task.title,
            instructions = task.instructions.take(8_000),
            contextSummary = task.contextSummary.take(2_000),
            permissionMode = task.permissionMode.name,
            scopePaths = task.scopePaths,
        )
    }
}

/**
 * Recovery adapter. Reuses the existing TaskControlStore (atomic JSON per
 * task), CheckpointStore (file snapshots/undo), SubagentRuns (persisted
 * pending results) and the history summary fields on TaskRecord. It does not
 * create a second runtime or a second checkpoint store.
 */
class MadsRecovery(
    private val taskControlStore: TaskControlStore,
    private val checkpointStore: CheckpointStore? = null,
    private val subagentRuns: SubagentRuns? = null,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun save(snapshot: MadsRecoverySnapshot): TaskRecord {
        val encoded = json.encodeToString(MadsRecoverySnapshot.serializer(), snapshot)
        return taskControlStore.update(snapshot.taskId) { record ->
            record.copy(
                status = if (snapshot.phase == "completed") "idle" else "running",
                reason = snapshot.stoppedReason,
                turnId = snapshot.taskId,
                madsSnapshot = encoded,
                summaryOverride = snapshot.completedResults.lastOrNull()?.summaryForPm?.take(4_000)
                    ?: record.summaryOverride,
                completed = snapshot.phase == "completed",
            )
        }
    }

    fun restore(taskId: String): MadsRecoverySnapshot? {
        val raw = taskControlStore.flow(taskId).value.madsSnapshot?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { json.decodeFromString<MadsRecoverySnapshot>(raw) }.getOrNull()
    }

    fun pendingAfterRestore(taskId: String): List<MadsRecoveredTask> =
        restore(taskId)?.pendingNotCompleted().orEmpty()

    fun completedTaskIdsAfterRestore(taskId: String): Set<String> =
        restore(taskId)?.completedTaskIds.orEmpty()

    /** Completed results from a previous process, so PM does not call those agents again. */
    fun completedResultsAfterRestore(taskId: String): List<MadsAgentResult> =
        restore(taskId)?.completedResults?.mapNotNull { it.toResult() }.orEmpty()

    suspend fun pendingSubagentResults(sessionId: String): List<com.androidharness.appp.agent.SubagentRun> =
        subagentRuns?.pending(sessionId).orEmpty()

    suspend fun acknowledgeSubagentResult(sessionId: String, id: String) {
        subagentRuns?.acknowledge(sessionId, id)
    }

    suspend fun snapshotFile(
        sessionId: String,
        turnId: String,
        workspace: com.androidharness.appp.workspace.WorkspaceFs,
        relPath: String,
    ) {
        checkpointStore?.snapshot(sessionId, turnId, workspace, relPath)
    }

    suspend fun rewindFile(
        sessionId: String,
        turnId: String,
        workspace: com.androidharness.appp.workspace.WorkspaceFs,
    ): CheckpointStore.RewindResult? = checkpointStore?.rewind(sessionId, turnId, workspace)

    companion object {
        /** Builds a snapshot from a live execution. */
        fun snapshotFor(
            plan: MadsPmPlan,
            results: List<MadsAgentResult>,
            verdict: MadsReviewVerdict? = null,
            revisionRound: Int = 0,
            stoppedReason: String? = null,
            phase: String = "running",
            currentAgent: MadsAgentId? = null,
        ): MadsRecoverySnapshot = MadsRecoverySnapshot(
            taskId = plan.taskId,
            phase = phase,
            title = plan.title,
            currentAgent = currentAgent?.name,
            completedResults = results.map(MadsRecoveredResult::from),
            pendingTasks = plan.tasks
                .filter { task -> results.none { it.taskId == task.id } }
                .map(MadsRecoveredTask::from),
            reviewerStatus = verdict?.status?.name,
            revisionRound = revisionRound,
            stoppedReason = stoppedReason,
            updatedAtMs = System.currentTimeMillis(),
        )
    }
}
