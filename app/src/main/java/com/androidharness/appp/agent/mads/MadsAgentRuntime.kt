package com.androidharness.appp.agent.mads

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore

/**
 * Agent runtime lifecycle and concurrency control.
 *
 * One gate per MADS run limits how many agents execute at the same time; the
 * rest wait in a FIFO semaphore instead of spawning unbounded background work.
 * Completed or cancelled agents release their permit, and a failed agent never
 * stops the others. No second AndroidHarness service instance is created.
 */
class MadsAgentRuntime(
    maxConcurrency: Int = 2,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val capacity = maxConcurrency.coerceIn(1, MadsAgentId.all.size)
    private val semaphore = Semaphore(capacity)
    private val _running = MutableStateFlow(0)
    val running: StateFlow<Int> = _running.asStateFlow()
    private val _queued = MutableStateFlow(0)
    val queued: StateFlow<Int> = _queued.asStateFlow()
    private val jobs = mutableMapOf<String, Job>()

    val maxConcurrency: Int get() = capacity

    /** Runs [block] under a permit. A waiting task is counted as queued. */
    suspend fun <T> withAgentSlot(agent: MadsAgentId, block: suspend () -> T): T {
        _queued.value += 1
        try {
            semaphore.acquire()
        } catch (t: Throwable) {
            _queued.value = (_queued.value - 1).coerceAtLeast(0)
            throw t
        }
        _queued.value = (_queued.value - 1).coerceAtLeast(0)
        _running.value += 1
        try {
            return block()
        } finally {
            _running.value = (_running.value - 1).coerceAtLeast(0)
            semaphore.release()
        }
    }

    @Synchronized
    fun register(taskId: String, job: Job) {
        jobs[taskId]?.cancel()
        jobs[taskId] = job
    }

    @Synchronized
    fun unregister(taskId: String) {
        jobs.remove(taskId)
    }

    @Synchronized
    fun cancel(taskId: String) {
        jobs.remove(taskId)?.cancel()
    }

    @Synchronized
    fun cancelAll() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
    }

    @Synchronized
    fun activeTaskIds(): Set<String> = jobs.keys.toSet()

    fun snapshot(): MadsRuntimeSnapshot = MadsRuntimeSnapshot(
        running = _running.value,
        queued = _queued.value,
        activeTasks = activeTaskIds().size,
        updatedAtMs = clockMs(),
    )
}

data class MadsRuntimeSnapshot(
    val running: Int,
    val queued: Int,
    val activeTasks: Int,
    val updatedAtMs: Long,
)
