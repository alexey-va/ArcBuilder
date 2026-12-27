package ru.arc.buildertools

import com.google.gson.Gson
import com.google.gson.JsonArray
import ru.arc.paper.api.ArcRedisService
import ru.arc.paper.redis.PaperRedisClient
import ru.arc.redis.network.ValidatedRedisTopic
import ru.arc.redis.safety.BoundedJsonCodec
import ru.arc.redis.safety.JsonArrayContract
import ru.arc.redis.safety.JsonObjectContract
import ru.arc.redis.safety.JsonResourceBounds
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/** Worker-opened lease over ARC's existing primary group. The shared provider owns the transport. */
internal class BuilderReturnActivityRedis private constructor(
    private val redis: PaperRedisClient,
    private val owners: Set<UUID>,
    private val clockMillis: () -> Long,
) : AutoCloseable {
    val roster = CompletableFuture<Set<UUID>?>()
    private val observed = ConcurrentHashMap.newKeySet<UUID>()
    @Volatile private var valid = true
    @Volatile private var receivedAt = 0L

    val ready: Boolean get() {
        val received = receivedAt
        if (!valid || received <= 0) return false
        if (clockMillis() - received in 0L..MAX_ROSTER_AGE_MS &&
            redis.isConnected() && redis.isSubscriptionActive()
        ) return true
        // A later reconnect cannot account for frames missed on this observation.
        invalidate()
        return false
    }

    // ProxyARC PlayerListAnnouncer emits one complete array from the primary every second.
    // Its joinTime is a player's timestamp, not a frame timestamp. Never cache an empty roster.
    private val topic = ValidatedRedisTopic.open(
        redis = redis,
        channel = "arc.proxy_player_list",
        codec = rosterCodec,
        originAllowed = { it == "proxy" },
        onMessage = { frame, _ ->
            val now = clockMillis()
            val previous = receivedAt
            require(previous == 0L || now - previous in 0L..MAX_ROSTER_AGE_MS)
            val players = builderReturnOnlineIds(frame, now)
            players.filterTo(observed, owners::contains)
            receivedAt = now
            roster.complete(players)
        },
        onRejected = { invalidate() },
        onHandlerFailure = { invalidate() },
    )

    private fun invalidate() {
        valid = false
        roster.complete(null)
    }

    fun observed(owner: UUID) = owner in observed
    fun read(key: String, vararg fields: String) = redis.loadMapEntries(key, *fields)

    override fun close() {
        invalidate()
        try {
            topic.close()
        } finally {
            redis.close()
        }
    }

    companion object {
        private const val MAX_PLAYERS = 4_096
        private const val MAX_ROSTER_AGE_MS = 3_000L
        private val rosterCodec = BoundedJsonCodec(
            Gson(), JsonArray::class.java,
            JsonArrayContract(
                maxEntries = MAX_PLAYERS,
                elementContract = JsonObjectContract(setOf("username", "server", "uuid", "joinTime")),
            ),
            JsonResourceBounds(
                maxCharacters = 1_048_576,
                maxDepth = 3,
                maxContainerEntries = MAX_PLAYERS,
                maxTotalNodes = 1 + MAX_PLAYERS * 5,
                maxStringCharacters = 64,
            ),
        ) { /* The handler validates scalar types and identity against the observation clock. */ }

        fun open(
            service: ArcRedisService,
            owners: Set<UUID>,
            clockMillis: () -> Long,
        ): BuilderReturnActivityRedis {
            val client = PaperRedisClient.openPrimary(service, "ArcBuilder")
            return try {
                BuilderReturnActivityRedis(client, owners, clockMillis)
            } catch (failure: Throwable) {
                client.close()
                throw failure
            }
        }
    }
}

private val rosterName = Regex("[A-Za-z0-9_]{1,16}")
private val rosterBackend = Regex("[A-Za-z0-9._-]{0,64}")

/** A blank server still denotes a connected player between destinations. Reject the entire
 * frame on a malformed identity: dropping that row could incorrectly authorize a deletion. */
internal fun builderReturnOnlineIds(frame: JsonArray, now: Long): Set<UUID> = buildSet {
    for (element in frame) {
        val row = element.asJsonObject
        fun text(key: String): String {
            val field = requireNotNull(row.get(key)).asJsonPrimitive
            require(field.isString)
            return field.asString
        }
        val raw = text("uuid")
        val id = UUID.fromString(raw)
        require(id.toString() == raw && add(id))
        require(rosterName.matches(text("username")) && rosterBackend.matches(text("server")))
        val joined = requireNotNull(row.get("joinTime")).asJsonPrimitive
        require(joined.isNumber && joined.asString.toLongOrNull()?.let { it in 1..now } == true)
    }
}
