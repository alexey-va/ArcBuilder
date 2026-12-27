package ru.arc.buildertools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.buildertools.BuilderReturnTelemetry.Evidence
import ru.arc.telemetry.PlayerTelemetryCursor
import ru.arc.telemetry.PlayerTelemetryEvent
import ru.arc.telemetry.PlayerTelemetryPage
import ru.arc.telemetry.PlayerTelemetryQuery
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class BuilderReturnTelemetryTest : FunSpec({
    test("only the proxy's closed covered window proves absence, with a second veto for the delivery tail") {
        val requests = mutableListOf<PlayerTelemetryQuery>()
        val history = BuilderReturnTelemetry({ true }) { request ->
            requests.add(request)
            CompletableFuture.completedFuture(builderReturnTelemetryPage(request, NOW))
        }
        history.check(OWNER, CUTOFF, NOW) { true }.get(1, TimeUnit.SECONDS) shouldBe Evidence.CLEAR
        val expected = PlayerTelemetryQuery(
            fromInclusive = CUTOFF, untilExclusive = NOW - 120_000L, playerId = "$OWNER",
            server = "proxy", source = "proxy", includeQa = true, limit = 1,
        )
        requests shouldBe listOf(expected, expected.copy(fromInclusive = expected.untilExclusive, untilExclusive = NOW))
    }

    test("even a single proxy event vetoes absence, including a delivered short visit in the tail") {
        for (window in listOf(0, 1)) {
            for (event in listOf("connection.login", "server.connected", "connection.resume", "connection.end")) {
                readHistory(window) { page ->
                    page.copy(events = listOf(PlayerTelemetryEvent(
                        occurredAt = page.fromInclusive, server = "proxy", source = "proxy",
                        playerId = "$OWNER", event = event, qa = true,
                    )))
                } shouldBe Evidence.SEEN
            }
        }
    }

    test("missing or contradictory coverage, gaps, stale writers and partial pages never authorize expiry") {
        val changes = listOf<(PlayerTelemetryPage) -> PlayerTelemetryPage>(
            { it.copy(historyCovered = !it.historyCovered) },
            { it.copy(fromInclusive = it.fromInclusive + 1) },
            { it.copy(untilExclusive = it.untilExclusive - 1) },
            { it.copy(coverageFrom = null) },
            { it.copy(coverageFrom = CUTOFF + 1) },
            { it.copy(coverageGapFrom = CUTOFF - 10) },
            { it.copy(coverageGapFrom = NOW - 1) },
            { it.copy(retainedFrom = CUTOFF + 1) },
            { it.copy(nodesObserved = 0) },
            { it.copy(nodesObserved = 2) },
            { it.copy(oldestNodeLastSeenAt = null) },
            { it.copy(oldestNodeLastSeenAt = NOW + 1) },
            { it.copy(oldestNodeLastSeenAt = NOW - 120_001) },
            { it.copy(oldestNodeCoverageThrough = null) },
            { it.copy(oldestNodeCoverageThrough = NOW + 1) },
            { it.copy(oldestNodeCoverageThrough = NOW - 120_001) },
            { it.copy(complete = false) },
            { it.copy(hasMore = true) },
            { it.copy(nextCursor = PlayerTelemetryCursor(it.fromInclusive, "$OWNER")) },
        )
        for (window in listOf(0, 1)) {
            for (change in changes) readHistory(window, change) shouldBe Evidence.UNAVAILABLE
        }
    }

    test("a change of writer or a regressing watermark between reads invalidates the first response") {
        readHistory(1) { it.copy(coverageFrom = CUTOFF - 1) } shouldBe Evidence.UNAVAILABLE
        readHistory(1) { it.copy(oldestNodeLastSeenAt = NOW - 60_000) } shouldBe Evidence.UNAVAILABLE
        readHistory(1) { it.copy(oldestNodeCoverageThrough = NOW - 60_000) } shouldBe Evidence.UNAVAILABLE
        readHistory(1) { it.copy(oldestNodeCoverageThrough = NOW, historyCovered = true) } shouldBe Evidence.CLEAR
    }

    test("a lost module or interrupted observation does not schedule another request") {
        for (stop in listOf("module", "roster")) {
            var requests = 0
            val history = BuilderReturnTelemetry({ stop != "module" || requests == 0 }) { request ->
                requests++
                CompletableFuture.completedFuture(builderReturnTelemetryPage(request, NOW))
            }
            history.check(OWNER, CUTOFF, NOW) { stop != "roster" || requests == 0 }
                .get(1, TimeUnit.SECONDS) shouldBe Evidence.UNAVAILABLE
            requests shouldBe 1
        }
    }
})

private const val NOW = 1_800_000_000_000L
private const val CUTOFF = NOW - 30L * 86_400_000
private val OWNER: UUID = UUID.fromString("21234567-aaaa-4890-9021-111111111111")

private fun readHistory(
    window: Int,
    change: (PlayerTelemetryPage) -> PlayerTelemetryPage,
): Evidence {
    var index = 0
    val history = BuilderReturnTelemetry({ true }) { request ->
        val page = builderReturnTelemetryPage(request, NOW)
        CompletableFuture.completedFuture(if (index++ == window) change(page) else page)
    }
    return history.check(OWNER, CUTOFF, NOW) { true }.get(1, TimeUnit.SECONDS)
}

/** Synthetic ARC response for unit tests and the isolated real-Redis fixture. */
fun builderReturnTelemetryPage(request: PlayerTelemetryQuery, now: Long) = PlayerTelemetryPage(
    fromInclusive = request.fromInclusive, untilExclusive = request.untilExclusive,
    coverageFrom = now - 60L * 86_400_000, coverageGapFrom = null, retainedFrom = now - 90L * 86_400_000,
    nodesObserved = 1L, oldestNodeLastSeenAt = now - 20_000, oldestNodeCoverageThrough = now - 30_000,
    historyCovered = request.untilExclusive <= now - 30_000, events = emptyList(), hasMore = false, nextCursor = null,
)
