package eu.kanade.tachiyomi.ui.reader.translator

import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The single translation queue for the reader.
 *
 * One worker only: there is one chatbot conversation, so pages are translated
 * strictly one at a time. Priority, highest first:
 *   1. [Tier.Current]   — the page(s) on screen / manually requested
 *   2. [Tier.Ahead]     — the next pages, nearest first (all modes)
 *   3. [Tier.Scanning]  — the rest of the chapter, in page order
 *
 * On every page change the controller re-offers the ahead window; jobs that
 * fell out of the window are dropped (scanning jobs are kept), and a queued
 * job that became current is promoted instead of duplicated.
 *
 * A running job is never preempted: its message is already in the chatbot
 * conversation, and sending another one mid-reply would corrupt both. The
 * current page simply becomes the next job.
 */
class TranslationQueue(
    scope: CoroutineScope,
    private val execute: suspend (Job) -> Unit,
    private val onQueueChanged: (List<Job>) -> Unit = {},
) {
    enum class Tier { Current, Ahead, Scanning }

    data class Job(
        val key: PageKey,
        val page: ReaderPage,
        var tier: Tier,
        /** Distance from the current page for Ahead ordering; page index for Scanning. */
        var order: Int,
    )

    private val mutex = Mutex()
    private val pending = mutableListOf<Job>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    var running: Job? = null
        private set

    init {
        scope.launch {
            while (true) {
                val job = mutex.withLock {
                    val next = pending.minWithOrNull(
                        compareBy<Job>({ it.tier.ordinal }, { it.order }, { it.key.index }),
                    )
                    if (next != null) {
                        pending.remove(next)
                        running = next
                        onQueueChanged(pending.toList())
                    }
                    next
                }
                if (job == null) {
                    wake.receive()
                    continue
                }
                try {
                    execute(job)
                } finally {
                    running = null
                }
            }
        }
    }

    /** Offers a job, or promotes/reorders the existing one for the same page. */
    suspend fun offer(page: ReaderPage, tier: Tier, order: Int) {
        val key = page.translationKey() ?: return
        mutex.withLock {
            if (running?.key == key) return
            val existing = pending.firstOrNull { it.key == key }
            if (existing == null) {
                pending += Job(key, page, tier, order)
            } else if (tier.ordinal < existing.tier.ordinal ||
                (tier == existing.tier && order < existing.order)
            ) {
                existing.tier = tier
                existing.order = order
            }
            onQueueChanged(pending.toList())
        }
        wake.trySend(Unit)
    }

    /**
     * Drops Ahead jobs outside [keepKeys] (the current ahead window) and, when
     * [dropScanning] is set, all Scanning jobs. Current jobs are never dropped
     * here; chapter changes clear the queue explicitly.
     */
    suspend fun prune(keepKeys: Set<PageKey>, dropScanning: Boolean) {
        mutex.withLock {
            pending.removeAll { job ->
                when (job.tier) {
                    Tier.Current -> false
                    Tier.Ahead -> job.key !in keepKeys
                    Tier.Scanning -> dropScanning
                }
            }
            onQueueChanged(pending.toList())
        }
    }

    /** Drops every queued job of another chapter (running job finishes). */
    suspend fun retainChapter(chapterId: Long) {
        mutex.withLock {
            pending.removeAll { it.key.chapterId != chapterId }
            onQueueChanged(pending.toList())
        }
    }

    suspend fun clear() {
        mutex.withLock {
            pending.clear()
            onQueueChanged(emptyList())
        }
    }

    suspend fun snapshot(): List<Job> = mutex.withLock { pending.toList() }

    suspend fun isQueuedOrRunning(key: PageKey): Boolean = mutex.withLock {
        running?.key == key || pending.any { it.key == key }
    }
}

/** PageKey for a reader page, or null if its chapter has no database id. */
fun ReaderPage.translationKey(): PageKey? {
    val chapterId = runCatching { chapter.chapter.id }.getOrNull() ?: return null
    return PageKey(chapterId, index)
}
