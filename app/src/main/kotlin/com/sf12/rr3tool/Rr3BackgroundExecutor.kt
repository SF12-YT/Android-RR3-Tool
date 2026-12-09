package com.sf12.rr3tool

import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared bounded worker pool for depot I/O, parsing, previews and other
 * non-UI work. A small fixed pool avoids creating a fresh OS thread for every
 * tap while still allowing independent jobs to run concurrently.
 */
internal object Rr3BackgroundExecutor {
    private val nextWorkerId = AtomicInteger(1)
    private val workerCount = Runtime.getRuntime().availableProcessors()
        .coerceIn(2, 4)

    private val executor = Executors.newFixedThreadPool(
        workerCount,
        ThreadFactory { task ->
            Thread(task, "rr3-worker-${nextWorkerId.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
    )

    fun execute(task: () -> Unit) {
        executor.execute { task() }
    }
}
