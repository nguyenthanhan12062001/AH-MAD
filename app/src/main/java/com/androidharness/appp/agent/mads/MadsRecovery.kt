package com.androidharness.appp.agent.mads

import com.androidharness.appp.agent.PermissionMode
import com.androidharness.appp.agent.TaskControlStore
import com.androidharness.appp.agent.TaskRecord
import com.androidharness.appp.data.CheckpointStore
import com.androidharness.appp.agent.SubagentRuns
import kotlinx.serialization.Serializable

/** Saved MADS state. No private chain-of-thought; only real work/results. */
@Serializable
data class MadsRecoverySnapshot(
    val taskId: String,
    val phase: String,
    val currentAgent: String? = null,
    val completedResults: List<MadsRecoveredResult> = emptyList(),
    val pendingTasks: List<MadsRecoveredTask> = emptyList(),
    val reviewerStatus: String? = null,
    val revisionRound: Int = 0,
    val stoppedReason: String? = null,
    val updatedAtMs: Long = 0L,
) {
    val completedTaskIds: Set<String> get() = completedResults.map { it.taskId }.toSet()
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
        val st = MadsAgentResultStatus.entries.firstOrNull { it.name == status } ?: MadsAgentResultStatus.COMPLETED
        return MadsAgentResult(
            agent = id,
            taskId = taskId,
            status = st,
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
            output = result.output.take(32000),
            summaryForPm = result.summaryForPm.take(4000),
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
) {
    fun toPmTask(): MadsPmTask? {
        val agentId = MadsAgentId.entries.firstOrNull { it.name == agent } ?: return null
        val mode = PermissionMode.entries.firstOrNull { it.name == permissionMode } ?: PermissionMode.CONFIRM_RISKY
        return MadsPmTask(id = id, agent = agentId, title = title, instructions = instructions, contextSummary = contextSummary, permissionMode = mode)
    }

    companion object {
        fun from(task: MadsPmTask) = MadsRecoveredTask(
            id = task.id,
            agent = task.agent.name,
            title = task.title,
            instructions = task.instructions.take(8000),
            contextSummary = task.contextSummary.take(2000),
            permissionMode = task.permissionMode.name,
        )
    }
}

/**
 * Phase 7 recovery adapter. Reuses TaskControlStore atomic JSON, CheckpointStore
 * file snapshots/undo, SubagentRuns persisted pending results, HistoryCompactor
 * summary fields in TaskRecord. Does not create a second agent runtime.
 */
class MadsRecovery(
    private val taskControlStore: TaskControlStore,
    private val checkpointStore: CheckpointStore? = null,
    private val subagentRuns: SubagentRuns? = null,
) {
    fun save(snapshot: MadsRecoverySnapshot): TaskRecord {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
            .encodeToString(MadsRecoverySnapshot.serializer(), snapshot)
        return taskControlStore.update(snapshot.taskId) { record ->
            record.copy(
                status = if (snapshot.phase == "completed") "paused" else "running",
                reason = snapshot.stoppedReason,
                turnId = snapshot.taskId,
                pins = json,
                summaryOverride = snapshot.completedResults.lastOrNull()?.summaryForPm?.take(4000) ?: record.summaryOverride,
                completed = snapshot.phase == "completed",
            )
        }
    }

    fun restore(taskId: String): MadsRecoverySnapshot? {
        val record = taskControlStore.flow(taskId).value
        val raw = record.pins.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                .decodeFromString<MadsRecoverySnapshot>(raw)
        }.getOrNull()
    }

    fun pendingAfterRestore(taskId: String): List<MadsRecoveredTask> =
        restore(taskId)?.pendingNotCompleted().orEmpty()

    fun completedTaskIdsAfterRestore(taskId: String): Set<String> =
        restore(taskId)?.completedTaskIds.orEmpty()

    suspend fun pendingSubagentResults(sessionId: String): List<com.androidharness.appp.agent.SubagentRun> =
        subagentRuns?.pending(sessionId).orEmpty()

    suspend fun acknowledgeSubagentResult(sessionId: String, id: String) { subagentRuns?.acknowledge(sessionId, id) }

    suspend fun snapshotFile(sessionId: String, turnId: String, workspace: com.androidharness.appp.workspace.WorkspaceFs, relPath: String) {
        checkpointStore?.snapshot(sessionId, turnId, workspace, relPath)
    }

    suspend fun rewindFile(sessionId: String, turnId: String, workspace: com.androidharness.appp.workspace.WorkspaceFs): CheckpointStore.RewindResult? =
        checkpointStore?.rewind(sessionId, turnId, workspace)
}

