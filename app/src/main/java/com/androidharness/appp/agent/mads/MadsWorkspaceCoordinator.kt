package com.androidharness.appp.agent.mads

import com.androidharness.appp.workspace.WorkspaceFs
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

data class MadsLeaseRef(val agent: MadsAgentId, val taskId: String)

data class MadsWorkspaceConflict(
    val path: String,
    val holder: MadsLeaseRef,
    val requester: MadsLeaseRef,
    val detail: String,
    val detectedAtMs: Long,
)

/** A per-path write lease. Reads stay open to every agent. */
data class MadsWorkspaceLease(
    val id: String,
    val agent: MadsAgentId,
    val taskId: String,
    val paths: Set<String>,
    val baseline: Map<String, String?>,
)

/**
 * Per-resource (file) write coordination for the shared workspace.
 *
 * It does not lock the whole workspace: only the paths a task declares are
 * leased, so independent agents keep working in parallel. A conflicting write
 * waits for the current owner (bounded), and a post-run check reports files
 * changed by someone else so PM can resolve it instead of silently overwriting.
 *
 * Diff/undo stays in the existing CheckpointStore/WorkspaceFileHistory; this
 * class only decides who may write a path right now.
 */
class MadsWorkspaceCoordinator(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val guard = Mutex()
    private val owners = mutableMapOf<String, MadsLeaseRef>()
    private val leases = mutableMapOf<String, MadsWorkspaceLease>()
    /** Paths each task actually edited, learned from real FileEdited events. */
    private val lazyPaths = mutableMapOf<String, MutableSet<String>>()
    private val waiters = mutableMapOf<String, MutableList<CompletableDeferred<Unit>>>()

    private val _conflicts = MutableSharedFlow<MadsWorkspaceConflict>(extraBufferCapacity = 64)
    val conflicts: SharedFlow<MadsWorkspaceConflict> = _conflicts.asSharedFlow()

    /**
     * Lease [paths] for one task. Returns null when the paths stay busy for
     * [timeoutMs]; PM then reports the conflict instead of writing blindly.
     */
    suspend fun acquire(
        agent: MadsAgentId,
        taskId: String,
        paths: Collection<String>,
        workspace: WorkspaceFs? = null,
        timeoutMs: Long = 180_000,
    ): MadsWorkspaceLease? {
        val wanted = paths.map(::normalize).filter { it.isNotBlank() }.toSet()
        val requester = MadsLeaseRef(agent, taskId)
        val baselines = wanted.associateWith { hashOf(workspace, it) }
        val deadline = clockMs() + timeoutMs
        suspend fun dropWaiters(mine: List<Pair<String, CompletableDeferred<Unit>>>) {
            guard.withLock {
                mine.forEach { (path, waiter) ->
                    waiters[path]?.let { list ->
                        list.remove(waiter)
                        if (list.isEmpty()) waiters.remove(path)
                    }
                }
            }
        }
        while (true) {
            val blockers = mutableListOf<Pair<String, MadsLeaseRef>>()
            var registered: MadsWorkspaceLease? = null
            var mine = emptyList<Pair<String, CompletableDeferred<Unit>>>()
            guard.withLock {
                wanted.forEach { path ->
                    val owner = owners[path]
                    if (owner != null && owner.taskId != taskId) blockers += path to owner
                }
                if (blockers.isEmpty()) {
                    val lease = MadsWorkspaceLease(
                        id = "$taskId:${clockMs()}",
                        agent = agent,
                        taskId = taskId,
                        paths = wanted,
                        baseline = baselines,
                    )
                    wanted.forEach { owners[it] = requester }
                    leases[lease.id] = lease
                    registered = lease
                } else {
                    mine = blockers.map { (path, _) ->
                        val waiter = CompletableDeferred<Unit>()
                        waiters.getOrPut(path) { mutableListOf() }.add(waiter)
                        path to waiter
                    }
                }
            }
            registered?.let { return it }
            blockers.forEach { (path, holder) ->
                _conflicts.tryEmit(
                    MadsWorkspaceConflict(
                        path = path,
                        holder = holder,
                        requester = requester,
                        detail = "Waiting for ${holder.agent.displayName} to finish writing $path",
                        detectedAtMs = clockMs(),
                    ),
                )
            }
            if (clockMs() >= deadline) {
                dropWaiters(mine)
                return null
            }
            val waits = mine.map { it.second }
            if (waits.isEmpty()) {
                dropWaiters(mine)
                return null
            }
            if (withTimeoutOrNull(deadline - clockMs()) { waits.forEach { it.await() } } == null) {
                dropWaiters(mine)
                return null
            }
        }
    }

    /** Records a real edit; returns false when another active task owns the path. */
    suspend fun recordEdit(lease: MadsWorkspaceLease, path: String, workspace: WorkspaceFs? = null): Boolean {        val normalized = normalize(path)
        var allowed = true
        guard.withLock {
            val owner = owners[normalized]
            if (owner != null && owner.taskId != lease.taskId) {
                allowed = false
                _conflicts.tryEmit(
                    MadsWorkspaceConflict(
                        path = normalized,
                        holder = owner,
                        requester = MadsLeaseRef(lease.agent, lease.taskId),
                        detail = "Concurrent edit detected on $normalized",
                        detectedAtMs = clockMs(),
                    ),
                )
            }
        }
        if (allowed && workspace != null) updateBaseline(lease, normalized, workspace)
        return allowed
    }

    /** Records an edit reported by the engine for [taskId]'s active lease. */
    suspend fun recordEditByTask(taskId: String, path: String, workspace: WorkspaceFs? = null): Boolean {
        val lease = guard.withLock { leases.values.firstOrNull { it.taskId == taskId } } ?: return true
        return recordEdit(lease, path, workspace)
    }

    /**
     * Learns a real write from the engine and claims the path for [taskId].
     * This is how conflicts are caught when the task did not declare its files
     * up front. Returns false when another task already owns the path.
     */
    suspend fun noteEdit(
        agent: MadsAgentId,
        taskId: String,
        path: String,
        workspace: WorkspaceFs? = null,
    ): Boolean {
        val normalized = normalize(path)
        if (normalized.isBlank()) return true
        val before = hashOf(workspace, normalized)
        var allowed = true
        guard.withLock {
            val owner = owners[normalized]
            if (owner != null && owner.taskId != taskId) {
                allowed = false
                _conflicts.tryEmit(
                    MadsWorkspaceConflict(
                        path = normalized,
                        holder = owner,
                        requester = MadsLeaseRef(agent, taskId),
                        detail = "Concurrent edit detected on $normalized",
                        detectedAtMs = clockMs(),
                    ),
                )
            } else {
                owners[normalized] = MadsLeaseRef(agent, taskId)
                lazyPaths.getOrPut(taskId) { mutableSetOf() }.add(normalized)
                // Keep every lease of this task in sync with its own last write.
                leases.values.filter { it.taskId == taskId && normalized in it.paths }.forEach { current ->
                    leases[current.id] = current.copy(baseline = current.baseline + (normalized to before))
                }
                val leaseId = "$taskId:lazy"
                val existing = leases[leaseId]
                leases[leaseId] = MadsWorkspaceLease(
                    id = leaseId,
                    agent = agent,
                    taskId = taskId,
                    paths = lazyPaths.getValue(taskId).toSet(),
                    baseline = (existing?.baseline.orEmpty()) + (normalized to before),
                )
            }
        }
        return allowed
    }

    /** Conflicts for everything [taskId] actually touched. */
    suspend fun verifyTask(taskId: String, workspace: WorkspaceFs?): List<MadsWorkspaceConflict> {
        val taskLeases = guard.withLock { leases.values.filter { it.taskId == taskId } }
        return taskLeases.flatMap { verify(it, workspace) }.distinctBy { it.path }
    }

    /**
     * Files changed by another writer while [lease] was active. Empty means the
     * task's baseline is still valid and the change may be applied/reported.
     */
    suspend fun verify(lease: MadsWorkspaceLease, workspace: WorkspaceFs?): List<MadsWorkspaceConflict> {
        if (workspace == null) return emptyList()
        val conflicts = mutableListOf<MadsWorkspaceConflict>()
        lease.baseline.forEach { (path, before) ->
            val after = hashOf(workspace, path)
            if (before != after) {
                val holder = owners[path] ?: MadsLeaseRef(lease.agent, lease.taskId)
                conflicts += MadsWorkspaceConflict(
                    path = path,
                    holder = holder,
                    requester = MadsLeaseRef(lease.agent, lease.taskId),
                    detail = "File changed during the task; inspect the diff before applying more edits",
                    detectedAtMs = clockMs(),
                )
            }
        }
        conflicts.forEach { _conflicts.tryEmit(it) }
        return conflicts
    }

    suspend fun release(lease: MadsWorkspaceLease) {
        val wake = mutableListOf<CompletableDeferred<Unit>>()
        guard.withLock {
            lease.paths.forEach { path ->
                if (owners[path]?.taskId == lease.taskId) owners.remove(path)
                waiters.remove(path)?.let { wake += it }
            }
            leases.remove(lease.id)
            lazyPaths.remove(lease.taskId)
        }
        wake.forEach { it.complete(Unit) }
    }

    suspend fun releaseTask(taskId: String) {
        val taskLeases = guard.withLock { leases.values.filter { it.taskId == taskId } }
        taskLeases.forEach { release(it) }
    }

    suspend fun activeOwner(path: String): MadsLeaseRef? = guard.withLock { owners[normalize(path)] }

    suspend fun activeTaskIds(): Set<String> = guard.withLock { leases.values.map { it.taskId }.toSet() }

    private suspend fun updateBaseline(lease: MadsWorkspaceLease, path: String, workspace: WorkspaceFs) {
        val hash = hashOf(workspace, path)
        guard.withLock {
            val current = leases[lease.id] ?: return@withLock
            leases[lease.id] = current.copy(baseline = current.baseline + (path to hash))
        }
    }

    private fun normalize(path: String): String = path.trim().trimStart('/').replace('\\', '/')

    /** Content hash of the current file; null when missing or unreadable. */
    private fun hashOf(workspace: WorkspaceFs?, path: String): String? {
        if (workspace == null) return null
        return runCatching {
            val node = workspace.resolve(path)
            if (!node.exists || !node.isFile) return null
            if (node.length > 2_000_000) return "size:${node.length}"
            MessageDigest.getInstance("SHA-256")
                .digest(node.readText().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }
}
