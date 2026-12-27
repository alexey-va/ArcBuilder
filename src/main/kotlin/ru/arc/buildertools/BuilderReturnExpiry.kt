package ru.arc.buildertools

import ru.arc.core.BoundedAsyncExecutor
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Never infer inactivity from a missing player file, an empty server or the time
 * a project paused. Only two matching network observations can retire free stock.
 */
internal class BuilderReturnExpiry(
    private val store: BuilderReturnStore,
    private val worker: BoundedAsyncExecutor,
    private val absent: (Collection<UUID>) -> CompletableFuture<Map<UUID, Long>>,
    private val guard: (Collection<UUID>) -> CompletableFuture<BuilderReturnActivityGuard?>,
    private val report: (Throwable) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val online = ConcurrentHashMap<UUID, Any>()
    private val sweeping = AtomicBoolean()
    @Volatile private var closed = false
    @Volatile private var cursor: UUID? = null

    fun presence(id: UUID, connected: Boolean) {
        if (closed) return
        // Keep this generation fenced until the queued timestamp itself is durable.
        // A fast reconnect must never be cleared by the previous quit's callback.
        val generation = Any()
        online[id] = generation
        val now = clock()
        worker.submit {
            if (store.available(id) && store.current(id)?.stock?.isNotEmpty() == true) {
                store.update(id) { box -> box.copy(lastPresence = maxOf(now, box.lastPresence)) }
            }
        }.whenComplete { _, failure ->
            if (failure != null) report(failure)
            else if (!connected) online.remove(id, generation)
        }
    }

    private fun offline(id: UUID) = !closed && !online.containsKey(id) && store.available(id)

    fun sweep(): CompletableFuture<Int> {
        if (closed || !sweeping.compareAndSet(false, true)) return CompletableFuture.completedFuture(0)
        return worker.submit {
            val page = store.expirable(clock(), PAGE_SIZE, cursor)
            cursor = page.lastOrNull()?.owner?.takeIf { page.size == PAGE_SIZE }
            page.filter { offline(it.owner) }.associateBy { it.owner }
        }.thenCompose { boxes ->
            if (closed || boxes.isEmpty()) return@thenCompose CompletableFuture.completedFuture(0)
            absent(boxes.keys).thenCompose verify@{ first ->
                val ids = boxes.keys.filter { it in first && offline(it) }
                if (ids.isEmpty()) return@verify CompletableFuture.completedFuture(0)
                guard(ids).thenCompose checked@{ proof ->
                    if (proof == null) return@checked CompletableFuture.completedFuture(0)
                    val checkedAt = clock()
                    worker.submit {
                        var expired = 0
                        for (id in ids) {
                            val seen = proof.lastSeen(id) ?: continue
                            if (first[id] != seen || !offline(id)) continue
                            val prior = boxes.getValue(id)
                            val result = store.update(id) { box ->
                                val now = clock()
                                if (now - checkedAt !in 0L..MAX_COMMIT_DELAY || !offline(id) ||
                                    box.revision != prior.revision || proof.lastSeen(id) != seen
                                ) box else box.expire(now, seen)
                            }
                            if (result.expiredNotice > prior.expiredNotice) expired++
                        }
                        expired
                    }.whenComplete { _, _ -> proof.close() }
                }
            }
        }.whenComplete { _, failure ->
            sweeping.set(false)
            if (failure != null && !closed) report(failure)
        }
    }

    override fun close() {
        closed = true
        online.clear()
    }

    companion object {
        const val PERIOD_TICKS = 20L * 60 * 5
        // Each candidate needs two sequential, indexed history reads per observation.
        // Bound each pass even when every owner on this page is eligible.
        private const val PAGE_SIZE = 16
        private const val MAX_COMMIT_DELAY = 5_000L
    }
}
