package ru.arc.buildertools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.paper.api.ArcRedisLease
import ru.arc.paper.api.ArcRedisListener
import ru.arc.paper.api.ArcRedisService
import ru.arc.paper.api.ArcRedisSettings
import ru.arc.telemetry.PlayerTelemetryEvent
import ru.arc.telemetry.PlayerTelemetryPage
import ru.arc.telemetry.PlayerTelemetryQuery
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BuilderReturnActivityTest : FunSpec({
    test("thirty complete days, exact UUIDs, bounded reads and a fresh check before expiry") {
        ActivityFixture().use { f ->
            val newer = UUID.randomUUID()
            val unknown = UUID.randomUUID()
            f.activity[newer.toString()] = (CUTOFF + 1).toString()
            f.check(listOf(OWNER, newer, unknown, OWNER)) shouldBe mapOf(OWNER to CUTOFF)
            f.reads shouldBe listOf(
                INGRESS to listOf("$OWNER", "$newer", "$unknown"),
                ACTIVITY to listOf(COVERAGE, "$OWNER", "$newer", "$unknown"),
            )
            f.activity["$OWNER"] = NOW.toString()
            f.check() shouldBe emptyMap()
            f.queries.map { it.playerId } shouldBe listOf("$OWNER", "$OWNER")
            f.leases.get() shouldBe 2
            f.released.get() shouldBe 2
            f.acquiringThread.startsWith("return-activity-test-") shouldBe true
        }
    }

    test("online anywhere including a connection without a backend never qualifies") {
        ActivityFixture().use { f ->
            for (backend in listOf("spawn", "survival", "parkour", "")) {
                f.check(frame = roster(OWNER, backend)) shouldBe emptyMap()
            }
            f.reads.size shouldBe 0
            f.queries.size shouldBe 0
        }
    }

    test("one stale, corrupt or missing player does not expire or block a supported neighbor") {
        ActivityFixture().use { f ->
            val peer = UUID.randomUUID()
            f.activity["$peer"] = (CUTOFF - 1).toString()
            for (invalid in listOf(null, "0", "-1", "+1", "0001", "bad", "${NOW + 1}", "${CUTOFF - 10_001}")) {
                f.activity["$OWNER"] = invalid
                f.check(listOf(OWNER, peer)) shouldBe mapOf(peer to CUTOFF - 1)
            }
        }
    }

    test("coverage must be mature, positive and no later than the UUID observation") {
        ActivityFixture().use { f ->
            for (invalid in listOf(null, "0", "bogus", "${NOW + 1}", "${CUTOFF + 1}")) {
                f.activity[COVERAGE] = invalid
                f.check() shouldBe emptyMap()
            }
            f.activity[COVERAGE] = CUTOFF.toString()
            f.check() shouldBe mapOf(OWNER to CUTOFF)
        }
    }

    test("an active or recently stranded ingress lease and malformed leases veto old activity") {
        ActivityFixture().use { f ->
            val token = UUID.randomUUID()
            for (value in listOf("${NOW + 30_000}:$token", "${NOW - 30_000}:$token", "bad", "1:bad", "1:$token:extra")) {
                f.sessions["$OWNER"] = value
                f.check() shouldBe emptyMap()
            }
            f.sessions["$OWNER"] = "${CUTOFF - 1}:$token"
            f.check() shouldBe mapOf(OWNER to CUTOFF)
        }
    }

    test("a live roster with a frozen activity writer cannot authorize a burn") {
        ActivityFixture().use { f ->
            val witness = UUID.randomUUID()
            val frame = roster(witness, "parkour")
            for (stale in listOf(null, "${NOW - 600_001}", "${NOW + 1}")) {
                f.activity["$witness"] = stale
                f.check(frame = frame) shouldBe emptyMap()
            }
            f.activity["$witness"] = "${NOW - 300_000}"
            f.check(frame = frame) shouldBe mapOf(OWNER to CUTOFF)
        }
    }

    test("invalid proxy origin, malformed or partial frames and duplicate UUIDs fail closed") {
        ActivityFixture().use { f ->
            f.check(origin = "survival") shouldBe emptyMap()
            val peer = UUID.randomUUID()
            f.activity["$peer"] = "$NOW"
            val row = roster(peer, "").removeSurrounding("[", "]")
            for (frame in listOf(
                "[", "[] trailing", "{}", "[{}]", "[$row,$row]",
                "[${row.replace(peer.toString(), "bad")}]",
                "[${row.replace("Builder", "x".repeat(65))}]",
                "[${row.replace("\"server\":\"\"", "\"server\":null")}]",
                "[${row.replace("$NOW", "${NOW + 1}")}]",
                "[${row.dropLast(1)},\"extra\":true}]",
                "[${row.dropLast(1)},\"server\":\"spawn\"}]",
            )) f.check(frame = frame) shouldBe emptyMap()
            f.reads.size shouldBe 0
            f.check() shouldBe mapOf(OWNER to CUTOFF)
        }
    }

    test("partial Redis responses, unavailable service, provider failure and lost subscription are not absence") {
        ActivityFixture().use { f ->
            BuilderReturnActivity(null, f.worker) { NOW }.use {
                it.absent(listOf(OWNER)).awaitResult() shouldBe emptyMap()
            }
            f.failAcquisition = true
            f.source.absent(listOf(OWNER)).awaitResult() shouldBe emptyMap()
            f.failAcquisition = false
            f.connected = false
            f.check() shouldBe emptyMap()
            f.connected = true
            f.subscribed = false
            f.check() shouldBe emptyMap()
            f.subscribed = true
            for (key in listOf(INGRESS, ACTIVITY)) {
                f.shortRead = key
                f.check() shouldBe emptyMap()
                f.shortRead = null
                f.failedRead = key
                f.check() shouldBe emptyMap()
                f.failedRead = null
            }
            f.check() shouldBe mapOf(OWNER to CUTOFF)
        }
    }

    test("a player seen during the read, invalidation, clock rollback and stale completions are all withheld") {
        ActivityFixture().use { f ->
            for (case in listOf("join", "malformed", "rollback", "late", "disconnect")) {
                f.now = NOW
                f.connected = true
                val answer = CompletableFuture<List<String?>>()
                f.delayedActivity = answer
                val result = f.source.absent(listOf(OWNER))
                val listener = f.nextFrame()
                f.startedRead.poll(2, TimeUnit.SECONDS) shouldBe ACTIVITY
                when (case) {
                    "join" -> listener.onMessage(CHANNEL, roster(OWNER, ""), "proxy")
                    "malformed" -> listener.onMessage(CHANNEL, "[{}]", "proxy")
                    "rollback" -> f.now--
                    "late" -> f.now += 5_001
                    "disconnect" -> f.connected = false
                }
                answer.complete(listOf("${CUTOFF - 10_000}", "$CUTOFF"))
                result.awaitResult() shouldBe emptyMap()
            }
        }
    }

    test("a short visit missing from the Redis hash is caught by the independent proxy journal") {
        ActivityFixture().use { f ->
            val peer = UUID.randomUUID()
            f.activity["$peer"] = "$CUTOFF"
            f.query = { request ->
                val page = builderReturnTelemetryPage(request, NOW)
                val login = PlayerTelemetryEvent(
                    occurredAt = NOW - 86_400_000, server = "proxy", playerId = "$OWNER",
                    source = "proxy", event = "server.connected", subject = "parkour",
                )
                CompletableFuture.completedFuture(if (request.playerId == "$OWNER") page.copy(events = listOf(login)) else page)
            }
            f.check(listOf(OWNER, peer)) shouldBe mapOf(peer to CUTOFF)
            f.queries.map { it.playerId } shouldBe listOf("$OWNER", "$peer", "$peer")
        }
    }

    test("no store, query errors and a network-wide coverage gap stop the scan before the next owner") {
        ActivityFixture().use { f ->
            f.historyAvailable = false
            f.check() shouldBe emptyMap()
            f.source.lastCheck shouldBe "history_unavailable"
            f.historyAvailable = true
            f.current = false
            f.check() shouldBe emptyMap()
            f.queries.size shouldBe 0
            f.current = true
            f.query = { CompletableFuture.failedFuture(IllegalStateException("SQL unavailable")) }
            f.check() shouldBe emptyMap()
            f.source.lastCheck shouldBe "source_error"
            val peer = UUID.randomUUID()
            f.activity["$peer"] = "$CUTOFF"
            f.query = { request ->
                CompletableFuture.completedFuture(builderReturnTelemetryPage(request, NOW).copy(historyCovered = false))
            }
            f.check(listOf(OWNER, peer)) shouldBe emptyMap()
            f.source.lastCheck shouldBe "history_unavailable"
            f.queries.map { it.playerId } shouldBe listOf("$OWNER", "$OWNER")
            f.released.get() shouldBe 4
        }
    }

    test("the final guard re-reads both activity and leases after telemetry completes") {
        for (change in listOf(ACTIVITY, INGRESS)) {
            ActivityFixture().use { f ->
                f.query = { request ->
                    if (change == ACTIVITY) f.activity["$OWNER"] = "$NOW"
                    else f.sessions["$OWNER"] = "${NOW + 30_000}:${UUID.randomUUID()}"
                    CompletableFuture.completedFuture(builderReturnTelemetryPage(request, NOW))
                }
                val pending = f.source.guard(listOf(OWNER))
                f.nextFrame()
                pending.awaitResult() shouldBe null
                f.reads.map { it.first } shouldBe listOf(INGRESS, ACTIVITY, INGRESS, ACTIVITY)
                f.released.get() shouldBe 1
            }
        }
    }

    test("guard stays subscribed until close and remembers a transfer even after the player leaves") {
        ActivityFixture().use { f ->
            val pending = f.source.guard(listOf(OWNER))
            val listener = f.nextFrame()
            val proof = checkNotNull(pending.awaitResult())
            proof.lastSeen(OWNER) shouldBe CUTOFF
            proof.lastSeen(UUID.randomUUID()) shouldBe null
            f.released.get() shouldBe 0
            f.source.guard(listOf(OWNER)).awaitResult() shouldBe null
            listener.onMessage(CHANNEL, roster(OWNER, ""), "proxy")
            listener.onMessage(CHANNEL, "[]", "proxy")
            proof.lastSeen(OWNER) shouldBe null
            proof.close()
            proof.close()
            f.released.get() shouldBe 1
            f.check() shouldBe mapOf(OWNER to CUTOFF)
        }
    }

    test("stale, invalidated, disconnected, closed or replaced observations veto the final commit") {
        for (reason in listOf("clock", "gap", "stale", "timeout", "invalid", "disconnect", "subscription", "reload", "stop")) {
            ActivityFixture().use { f ->
                val pending = f.source.guard(listOf(OWNER))
                val listener = f.nextFrame()
                val proof = checkNotNull(pending.awaitResult())
                proof.lastSeen(OWNER) shouldBe CUTOFF
                when (reason) {
                    "clock" -> f.now--
                    "gap" -> {
                        f.now += 3_001
                        listener.onMessage(CHANNEL, "[]", "proxy")
                    }
                    "stale" -> f.now += 3_001
                    "timeout" -> {
                        f.now += 2_500
                        listener.onMessage(CHANNEL, "[]", "proxy")
                        f.now += 2_501
                    }
                    "invalid" -> listener.onMessage(CHANNEL, "[{}]", "proxy")
                    "disconnect" -> f.connected = false
                    "subscription" -> f.subscribed = false
                    "reload" -> f.current = false
                    "stop" -> f.source.close()
                }
                proof.lastSeen(OWNER) shouldBe null
                if (reason == "disconnect" || reason == "subscription") {
                    f.connected = true
                    f.subscribed = true
                    listener.onMessage(CHANNEL, "[]", "proxy")
                    proof.lastSeen(OWNER) shouldBe null
                }
                proof.close()
                f.released.get() shouldBe 1
            }
        }
    }

    test("concurrent passes, oversize requests, close and late frames cannot reuse a proof") {
        ActivityFixture().use { f ->
            f.source.absent(List(257) { UUID.randomUUID() }).awaitResult() shouldBe emptyMap()
            f.source.absent(emptyList()).awaitResult() shouldBe emptyMap()
            val first = f.source.absent(listOf(OWNER))
            val listener = checkNotNull(f.pending.poll(2, TimeUnit.SECONDS))
            f.source.absent(listOf(OWNER)).awaitResult() shouldBe emptyMap()
            f.source.close()
            listener.onMessage(CHANNEL, "[]", "proxy")
            first.awaitResult() shouldBe emptyMap()
            f.source.absent(listOf(OWNER)).awaitResult() shouldBe emptyMap()
            f.leases.get() shouldBe 1
            f.released.get() shouldBe 1
        }
    }
})

private const val NOW = 1_800_000_000_000L
private const val CUTOFF = NOW - 30L * 24 * 60 * 60 * 1_000
private const val CHANNEL = "arc.proxy_player_list"
private const val ACTIVITY = "arc:player-activity:v1"
private const val COVERAGE = "_coverage_started_at"
private const val INGRESS = "arc.proxy_ingress_sessions.v1"
private val OWNER: UUID = UUID.fromString("21234567-aaaa-4890-9021-111111111111")

private fun roster(player: UUID, server: String) =
    """[{"uuid":"$player","username":"Builder","server":"$server","joinTime":$NOW}]"""

private fun <T> CompletableFuture<T>.awaitResult() = get(3, TimeUnit.SECONDS)

private class ActivityFixture : AutoCloseable {
    val worker = BoundedAsyncExecutor("return-activity-test", protectJvmShutdown = false)
    val leases = AtomicInteger()
    val released = AtomicInteger()
    val pending = LinkedBlockingQueue<ArcRedisListener>()
    val startedRead = LinkedBlockingQueue<String>()
    val reads = mutableListOf<Pair<String, List<String>>>()
    val activity = mutableMapOf<String, String?>(COVERAGE to "${CUTOFF - 10_000}", "$OWNER" to "$CUTOFF")
    val sessions = mutableMapOf<String, String>()
    var now = NOW
    var connected = true
    var subscribed = true
    var failAcquisition = false
    var acquiringThread = ""
    var failedRead: String? = null
    var shortRead: String? = null
    var delayedActivity: CompletableFuture<List<String?>>? = null
    private val service = object : ArcRedisService {
        override fun acquirePrimary(owner: String): ArcRedisLease {
            require(owner == "ArcBuilder" && !failAcquisition)
            acquiringThread = Thread.currentThread().name
            leases.incrementAndGet()
            return Lease()
        }

        override fun acquire(owner: String, settings: ArcRedisSettings, origin: String) = error("Use the primary lease")
        override fun diagnostics() = error("Not a presence source")
        override fun close() = error("Shared provider belongs to ArcCore")
    }
    val queries = mutableListOf<PlayerTelemetryQuery>()
    var historyAvailable = true
    var current = true
    var query: (PlayerTelemetryQuery) -> CompletableFuture<PlayerTelemetryPage> = {
        CompletableFuture.completedFuture(builderReturnTelemetryPage(it, now))
    }
    private val history = BuilderReturnTelemetry({ current }) { request ->
        queries.add(request)
        query(request)
    }
    val source = BuilderReturnActivity(service, worker, { history.takeIf { historyAvailable } }) { now }

    fun check(ids: List<UUID> = listOf(OWNER), frame: String = "[]", origin: String = "proxy"): Map<UUID, Long> {
        val result = source.absent(ids)
        nextFrame(frame, origin)
        return result.awaitResult()
    }

    fun nextFrame(frame: String = "[]", origin: String = "proxy"): ArcRedisListener =
        checkNotNull(pending.poll(2, TimeUnit.SECONDS)).also { it.onMessage(CHANNEL, frame, origin) }

    override fun close() {
        source.close()
        worker.closeAsync().awaitResult()
    }

    private inner class Lease : ArcRedisLease {
        private var attached: ArcRedisListener? = null
        override fun registerChannelUnique(channel: String, listener: ArcRedisListener) {
            require(channel == CHANNEL && attached == null)
            attached = listener
            pending.add(listener)
        }

        override fun unregisterChannel(channel: String, listener: ArcRedisListener) {
            require(channel == CHANNEL && attached === listener)
            attached = null
        }

        override fun loadMapEntries(key: String, vararg mapKeys: String): CompletableFuture<List<String?>> {
            reads += key to mapKeys.toList()
            if (key == failedRead) return CompletableFuture.failedFuture(IllegalStateException("Redis unavailable"))
            if (key == ACTIVITY) delayedActivity?.let { startedRead.add(key); return it }
            val source = when (key) {
                INGRESS -> sessions
                ACTIVITY -> activity
                else -> error("Unexpected key")
            }
            val fields = if (key == shortRead) mapKeys.drop(1) else mapKeys.toList()
            return CompletableFuture.completedFuture(fields.map(source::get))
        }

        override fun isConnected() = connected
        override fun isSubscriptionActive() = subscribed
        override fun close() { require(attached == null); released.incrementAndGet() }
        override fun publish(channel: String, message: String) = error("Read only")
        override fun saveMap(key: String, map: Map<String, String>) = error("Read only")
        override fun saveMapEntries(key: String, vararg keyValuePairs: String?) = error("Read only")
        override fun compareAndSetMapEntry(key: String, mapKey: String, expectedValue: String?, replacementValue: String?) =
            error("Read only")
        override fun loadMap(key: String) = error("No unbounded hash scans")
        override fun init() = error("Registration reconciles this lease")
        override fun healthCheck() = error("PING is not a presence source")
        override fun channelCount() = error("No channel enumeration")
        override fun channels() = error("No channel enumeration")
    }
}
