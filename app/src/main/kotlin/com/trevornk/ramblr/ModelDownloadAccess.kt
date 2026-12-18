package com.trevornk.ramblr

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The worker and settings screens run in the same app process. Only worker/background threads
 * take the lifetime lock. The monitor orders enqueue, cancellation and the final atomic rename.
 * WorkManager persists cancellation; the generation also fences old workers in this process
 * immediately, including workers waiting for the lifetime lock.
 */
internal class ModelDownloadAccess {
    private val lifetime = ReentrantLock()
    @Volatile private var generation: String? = null
    @Volatile var removing = false
        private set

    fun <T> exclusive(action: () -> T): T = lifetime.withLock(action)

    fun tryExclusive(action: () -> Unit) {
        if (!lifetime.tryLock()) return
        try {
            action()
        } finally {
            lifetime.unlock()
        }
    }

    @Synchronized fun enqueue(submit: (String?) -> Unit) {
        if (!removing) submit(generation)
    }

    @Synchronized fun cancel(cancelWork: () -> Unit) {
        generation = UUID.randomUUID().toString()
        cancelWork()
    }

    @Synchronized fun beginRemoval(): Boolean {
        if (removing) return false
        removing = true
        generation = UUID.randomUUID().toString()
        return true
    }

    @Synchronized fun endRemoval() {
        removing = false
    }

    fun isCancelled(requestGeneration: String?): Boolean =
        removing || generation?.let { it != requestGeneration } == true

    @Synchronized fun publish(isCancelled: () -> Boolean, rename: () -> Unit) {
        if (isCancelled()) throw DownloadCancelledException()
        rename()
    }

    companion object {
        private val byArchive = ConcurrentHashMap<String, ModelDownloadAccess>()
        fun forArchive(archive: String): ModelDownloadAccess =
            byArchive.computeIfAbsent(archive) { ModelDownloadAccess() }
    }
}
