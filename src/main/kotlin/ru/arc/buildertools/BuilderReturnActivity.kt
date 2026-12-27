package ru.arc.buildertools

import ru.arc.core.BoundedAsyncExecutor
import ru.arc.paper.api.ArcRedisService
import ru.arc.redis.activity.PlayerActivityStore
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Keep open until the storage commit has finished. Read again inside the final mutation. */
internal interface BuilderReturnActivityGuard : AutoCloseable {
    fun lastSeen(owner: UUID): Long?
}

/** Network checks only. An absent key is never permission to expire a chest. */
internal class BuilderReturnActivity(
    private val service: ArcRedisService?,
    private val worker: BoundedAsyncExecutor,
    private val telemetry: () -> BuilderReturnTelemetry? = { BuilderReturnTelemetry.open() },
    private val clockMillis: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val busy = AtomicBoolean()
    private val active = AtomicReference<BuilderReturnActivityRedis?>()
    @Volatile var lastCheck = if (service == null) "no_redis" else "idle"
        private set

    /** Preliminary snapshot. Match these exact observations with a live guard before committing. */
    fun absent(owners: Collection<UUID>): CompletableFuture<Map<UUID, Long>> {
        if (service == null || owners.size !in 1..MAX_BATCH || closed.get()) return none()
        val ids = owners.toSet()
        return acquire(ids, refresh = false).thenApply { proof ->
            proof?.use { guard ->
                buildMap<UUID, Long> { for (id in ids) guard.lastSeen(id)?.let { seen -> put(id, seen) } }
            } ?: emptyMap()
        }.copy() // Cancelling the caller's future must not suppress use/close.
    }

    fun guard(owners: Collection<UUID>): CompletableFuture<BuilderReturnActivityGuard?> {
        if (owners.size !in 1..MAX_BATCH) return noGuard()
        return acquire(owners.toSet(), refresh = true)
    }

    private fun acquire(ids: Set<UUID>, refresh: Boolean): CompletableFuture<BuilderReturnActivityGuard?> {
        if (service == null || closed.get()) return noGuard()
        val started = clockMillis()
        if (started <= ABSENCE_MS || !busy.compareAndSet(false, true)) return noGuard()
        lastCheck = "roster_pending"
        val result = CompletableFuture<BuilderReturnActivityGuard?>()
        worker.submit { if (closed.get()) null else BuilderReturnActivityRedis.open(service, ids, clockMillis) }
            .thenCompose { probe ->
                if (probe == null) return@thenCompose noGuard()
                active.set(probe)
                if (closed.get() || !timely(started)) return@thenCompose noGuard()
                probe.roster.thenCompose { online ->
                    if (online == null || !probe.ready || closed.get()) noGuard()
                    else {
                        lastCheck = "activity_pending"
                        checkOffline(probe, ids, online, started).thenCompose { candidates ->
                            verifyHistory(probe, candidates, online, started, refresh)
                        }
                    }
                }.orTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
            .handle { proof, failure ->
                if (failure == null && proof != null && !closed.get()) {
                    lastCheck = "verified"
                    return@handle proof
                }
                lastCheck = when {
                    failure != null -> "source_error"
                    lastCheck == "roster_pending" -> "roster_unavailable"
                    lastCheck == "activity_pending" -> "activity_unverified"
                    else -> lastCheck
                }
                release()
                val cause = (failure as? CompletionException)?.cause ?: failure
                if (cause is Error && cause !is LinkageError) throw cause
                if (cause is CancellationException && !closed.get()) throw cause
                null
            }.whenComplete { proof, failure ->
                if (failure != null) result.completeExceptionally(failure)
                else if (!result.complete(proof)) proof?.close()
            }
        return result
    }

    private fun verifyHistory(
        probe: BuilderReturnActivityRedis,
        candidates: Map<UUID, Long>,
        online: Set<UUID>,
        started: Long,
        refresh: Boolean,
    ): CompletableFuture<BuilderReturnActivityGuard?> {
        if (candidates.isEmpty()) return noGuard()
        lastCheck = "history_unavailable"
        val history = telemetry() ?: return noGuard()
        fun live() = !closed.get() && timely(started) && probe.ready && history.current()
        val verified = mutableMapOf<UUID, Long>()
        // ARC's store has a small shared query budget. Never occupy more than one slot.
        var next = CompletableFuture.completedFuture(true)
        for ((id, seen) in candidates) {
            next = next.thenCompose { covered ->
                if (!covered || !live()) CompletableFuture.completedFuture(false)
                else if (probe.observed(id)) CompletableFuture.completedFuture(true)
                else history.check(id, started - ABSENCE_MS, clockMillis(), ::live).thenApply { evidence ->
                    if (evidence == BuilderReturnTelemetry.Evidence.CLEAR) verified[id] = seen
                    evidence != BuilderReturnTelemetry.Evidence.UNAVAILABLE
                }
            }
        }
        return next.thenCompose { covered ->
            if (!covered || !live()) none()
            else if (verified.isEmpty()) {
                lastCheck = "recent_activity"
                none()
            }
            else if (!refresh) CompletableFuture.completedFuture<Map<UUID, Long>>(verified)
            else {
                lastCheck = "activity_pending"
                checkOffline(probe, verified.keys, online, started)
            }
        }.thenApply { latest ->
            if (latest.isEmpty() || !live()) return@thenApply null
            val issuedAt = clockMillis()
            object : BuilderReturnActivityGuard {
                private val released = AtomicBoolean()

                override fun lastSeen(owner: UUID): Long? = latest[owner]?.takeIf { seen ->
                    verified[owner] == seen && !released.get() && clockMillis() >= issuedAt &&
                        live() && !probe.observed(owner)
                }

                override fun close() {
                    if (released.compareAndSet(false, true)) release()
                }
            }
        }
    }

    private fun release() {
        try {
            active.getAndSet(null)?.close()
        } finally {
            busy.set(false)
        }
    }

    private fun checkOffline(
        probe: BuilderReturnActivityRedis,
        ids: Set<UUID>,
        online: Set<UUID>,
        started: Long,
    ): CompletableFuture<Map<UUID, Long>> {
        val candidates = ids.filterNot(online::contains)
        if (candidates.isEmpty()) {
            lastCheck = "recent_activity"
            return none()
        }
        val fields = candidates.map(UUID::toString).toTypedArray()
        // A parallel ingress lease spans server changes. Standalone proxies do not issue leases,
        // so an empty field is useful only together with the fresh, complete proxy roster.
        return probe.read(SESSIONS, *fields).thenCompose { sessions ->
            if (sessions.size != fields.size || closed.get() || !probe.ready) return@thenCompose none()
            // When anyone is online, check that Velocity's independent five-minute activity
            // writer is keeping up. A live roster alone cannot vouch for a frozen activity hash.
            val witness = online.firstOrNull()?.toString()
            val activityFields = if (witness == null) fields else fields + witness
            probe.read(PlayerActivityStore.REDIS_KEY, COVERAGE, *activityFields).thenApply { activity ->
                val now = clockMillis()
                if (activity.size != activityFields.size + 1 || !timely(started, now) || closed.get() ||
                    !probe.ready
                ) return@thenApply emptyMap()
                val cutoff = started - ABSENCE_MS
                val coverage = timestamp(activity.first()) ?: return@thenApply emptyMap()
                if (coverage > cutoff) return@thenApply emptyMap()
                if (witness != null) {
                    val recent = timestamp(activity.last()) ?: return@thenApply emptyMap()
                    if (recent !in (now - HEARTBEAT_GRACE_MS)..now) return@thenApply emptyMap()
                }
                lastCheck = "no_eligible_activity"
                buildMap<UUID, Long> {
                    candidates.forEachIndexed { index, owner ->
                        val seen = timestamp(activity[index + 1]) ?: return@forEachIndexed
                        if (seen in coverage..cutoff && !probe.observed(owner) &&
                            sessionAbsent(sessions[index], cutoff)
                        ) put(owner, seen)
                    }
                }
            }
        }
    }

    private fun timely(started: Long, now: Long = clockMillis()) =
        now >= started && now - started <= TIMEOUT_MS

    override fun close() {
        closed.set(true)
        active.getAndSet(null)?.close()
    }

    private companion object {
        const val MAX_BATCH = 256
        const val ABSENCE_MS = 30L * 24 * 60 * 60 * 1_000
        const val HEARTBEAT_GRACE_MS = 2L * 5 * 60 * 1_000
        const val TIMEOUT_MS = 5_000L
        const val COVERAGE = "_coverage_started_at"
        const val SESSIONS = "arc.proxy_ingress_sessions.v1"

        fun none() = CompletableFuture.completedFuture(emptyMap<UUID, Long>())
        fun noGuard() = CompletableFuture.completedFuture<BuilderReturnActivityGuard?>(null)

        fun timestamp(raw: String?): Long? =
            raw?.takeIf { it.length in 1..19 }?.toLongOrNull()?.takeIf { it > 0 && it.toString() == raw }

        // A stranded lease can outlive a crashed proxy. Its expiry is also evidence of a recent
        // connection, even if the last activity write was lost. Never delete or renew the lease.
        fun sessionAbsent(raw: String?, cutoff: Long): Boolean {
            if (raw == null) return true
            if (raw.length !in 38..56) return false
            val until = timestamp(raw.substringBefore(':')) ?: return false
            if (until > cutoff) return false
            val token = raw.substringAfter(':')
            return token.length == 36 && try {
                UUID.fromString(token).toString() == token
            } catch (_: IllegalArgumentException) {
                false
            }
        }
    }
}
