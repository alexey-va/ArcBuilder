package ru.arc.buildertools

import ru.arc.metrics.telemetry.PlayerTelemetryModule
import ru.arc.telemetry.PlayerTelemetryPage
import ru.arc.telemetry.PlayerTelemetryQuery
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Read-only view of the existing ARC store. A reload invalidates all outstanding observations. */
internal class BuilderReturnTelemetry(
    val current: () -> Boolean,
    private val query: (PlayerTelemetryQuery) -> CompletableFuture<PlayerTelemetryPage>,
) {
    enum class Evidence { CLEAR, SEEN, UNAVAILABLE }

    /**
     * ProxyARC journals connection.login, server.connected and connection.end independently of
     * Redis. Any proxy event for this UUID is a veto, including a resumed or very short visit.
     * Only the closed interval can provide positive evidence. Also search the delivery tail for
     * vetoes, then let the live roster and fresh activity/ingress reads guard that short interval.
     */
    fun check(owner: UUID, cutoff: Long, now: Long, live: () -> Boolean): CompletableFuture<Evidence> {
        val closed = request(owner, cutoff, now - MAX_LAG_MS)
        if (!current() || !live()) return CompletableFuture.completedFuture(Evidence.UNAVAILABLE)
        return query(closed).thenCompose { history ->
            val initial = history.evidence(closed, cutoff, now)
            if (!current() || !live() || !history.historyCovered) {
                return@thenCompose CompletableFuture.completedFuture(Evidence.UNAVAILABLE)
            }
            if (initial != Evidence.CLEAR) return@thenCompose CompletableFuture.completedFuture(initial)
            val tail = request(owner, closed.untilExclusive, now)
            query(tail).thenApply { recent ->
                if (!current() || !live() || recent.coverageFrom != history.coverageFrom ||
                    compareValues(recent.oldestNodeCoverageThrough, history.oldestNodeCoverageThrough) < 0 ||
                    compareValues(recent.oldestNodeLastSeenAt, history.oldestNodeLastSeenAt) < 0
                ) Evidence.UNAVAILABLE else recent.evidence(tail, cutoff, now)
            }
        }
    }

    private fun PlayerTelemetryPage.evidence(request: PlayerTelemetryQuery, cutoff: Long, now: Long): Evidence {
        val through = oldestNodeCoverageThrough ?: return Evidence.UNAVAILABLE
        val heartbeat = oldestNodeLastSeenAt ?: return Evidence.UNAVAILABLE
        val start = coverageFrom ?: return Evidence.UNAVAILABLE
        if (fromInclusive != request.fromInclusive || untilExclusive != request.untilExclusive ||
            nodesObserved != 1L || coverageGapFrom != null || start !in 1..cutoff || retainedFrom !in 1..cutoff ||
            heartbeat !in (now - MAX_LAG_MS)..now || through !in (now - MAX_LAG_MS)..now ||
            historyCovered != (through >= untilExclusive)
        ) return Evidence.UNAVAILABLE
        if (events.isNotEmpty()) return Evidence.SEEN
        return if (complete && !hasMore && nextCursor == null) Evidence.CLEAR else Evidence.UNAVAILABLE
    }

    private fun request(owner: UUID, from: Long, until: Long) = PlayerTelemetryQuery(
        // Supply all arguments across the plugin boundary to use the ordinary JVM constructor.
        fromInclusive = from, untilExclusive = until, playerId = owner.toString(), playerName = null,
        sessionId = null, server = "proxy", source = "proxy", event = null, subject = null,
        includeQa = true, limit = 1, cursor = null, legacy = false,
    )

    companion object {
        // The shared writer advances its watermark on a 60 s heartbeat, occasionally one beat late.
        private const val MAX_LAG_MS = 120_000L

        fun open(): BuilderReturnTelemetry? {
            val store = PlayerTelemetryModule.storeOrNull() ?: return null
            return BuilderReturnTelemetry({ PlayerTelemetryModule.storeOrNull() === store }, store::query)
        }
    }
}
