package ru.arc.buildertools

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.william278.husksync.HuskSync
import net.william278.husksync.api.BukkitHuskSyncAPI
import net.william278.husksync.data.Data
import net.william278.husksync.data.DataSnapshot
import net.william278.husksync.data.Identifier
import net.william278.husksync.data.Serializer
import net.william278.husksync.data.UserDataHolder
import net.william278.husksync.database.Database
import net.william278.husksync.event.BukkitDataSaveEvent
import net.william278.husksync.event.BukkitPreSyncEvent
import net.william278.husksync.event.BukkitSyncCompleteEvent
import net.william278.husksync.user.BukkitUser
import net.william278.husksync.user.User
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.server.PluginDisableEvent
import org.bukkit.plugin.Plugin
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TaskScheduler
import ru.arc.core.Tasks
import ru.arc.core.TickConstants
import java.lang.ref.WeakReference
import java.time.Instant
import java.util.IdentityHashMap
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** The optional API stays behind a factory with only native types in its signature. */
internal fun bindBuilderReturnHuskSync(
    plugin: Plugin,
    provider: Plugin,
    worker: BoundedAsyncExecutor,
    source: String,
): BuilderReturnPersistence {
    val api = BukkitHuskSyncAPI.getInstance()
    check(api.plugin === provider) { "Unexpected HuskSync instance" }
    return BuilderReturnPersistenceHuskSync(plugin, provider, worker, source, api)
}

internal class BuilderReturnPersistenceHuskSync(
    plugin: Plugin,
    provider: Plugin,
    private val worker: BoundedAsyncExecutor,
    private val source: String,
    private val api: BukkitHuskSyncAPI,
    scheduler: TaskScheduler = Tasks.scheduler,
    private val now: () -> Instant = Instant::now,
) : BuilderReturnPersistenceSession(plugin, provider) {
    private val open = AtomicBoolean(true)
    private val tasks = LifecycleTaskScope(scheduler)
    private val waiting = mutableSetOf<CompletableFuture<Unit>>()

    init {
        require(BuilderBookInstance.SERVER_NAME.matches(source))
        api.registerDataSerializer(RETURN_KEY, ReturnSerializer)
        ReturnSessions.install(plugin, worker)
    }

    override fun profileReady(player: Player): Boolean {
        if (ReturnSessions.active(player) == null || api.plugin.isDisabling) return false
        if (!api.plugin.settings.synchronization.isFeatureEnabled(Identifier.INVENTORY)) return false
        val user = api.getUser(player)
        return user.player === player && !user.isLocked && !user.hasDisconnected()
    }

    override fun canReturn(player: Player): Boolean {
        val session = ReturnSessions.active(player) ?: return false
        // A vendor write may have passed its save event and still be invisible to SQL.
        // Only returns need this gap. Normal inventory use can start as soon as sync succeeds.
        return (session.confirmed || session.firstSave != null) &&
            now().epochSecond > session.nativeSecond &&
            !api.plugin.settings.synchronization.doAutoPin(DataSnapshot.SaveCause.API) &&
            api.getDataSerializer(RETURN_KEY).orElse(null) === ReturnSerializer
    }

    override fun read(player: Player): UUID? = receipts(api.getUser(player))[source]

    override fun beforeReservation(player: Player): () -> Boolean {
        if (!current(player)) return { false }
        val target = target(player, api.getUser(player))
        val clock = now
        return { target.available(clock()) }
    }

    private fun target(player: Player, online: BukkitUser) = Target(
        User(online.uuid, player.name), open, checkNotNull(ReturnSessions.active(player)),
        api.plugin, api.plugin.database, api.plugin.settings.synchronization.maxUserDataSnapshots,
    )

    private class Target(
        val account: User,
        private val open: AtomicBoolean,
        private val session: ReturnSession,
        private val husk: HuskSync,
        val database: Database,
        private val maximum: Int,
    ) {
        private val revision = session.revision
        fun current() = open.get() && session.active && session.revision == revision
        fun available(captured: Instant): Boolean {
            if (!current() || maximum <= 0) return false
            val count = database.getUnpinnedSnapshotCount(account)
            if (count !in 0..maximum) return false
            // MySqlDatabase orders by DATETIME (whole seconds) with no tie breaker. Never
            // append an older or same-second snapshot over another server's current row.
            val latest = database.getLatestSnapshot(account).orElse(null) ?: return false
            // 4.1 reads the original sub-second timestamp from the blob, not the SQL column.
            if (latest.isInvalid || lastSqlSecond(latest.timestamp.toInstant()) >= captured.epochSecond) return false
            // A zero count may be a swallowed SQLException or a pinned-only account.
            // An unpinned latest row contradicts zero. Don't bypass the limit on SQL failure.
            if (count == 0 && !latest.isPinned) return false
            if (count == 0 || !session.confirmed) {
                if (!session.confirmed && latest.id != session.firstSave) return false
                if (!decodedInventory(latest, husk)) return false
                session.confirmed = true
            }
            return current()
        }
    }

    override fun save(player: Player, token: UUID): CompletableFuture<Unit> {
        val online = api.getUser(player)
        val target = target(player, online)
        val marks = receipts(online) + (source to token)
        val wire = marks.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" }
        // The native caller verified all slots in this turn. A concurrent WORLD_SAVE which
        // started before this marker was installed must not publish the older inventory.
        online.customDataStore[RETURN_KEY] = ReturnData(wire)
        ReturnSessions.captured(player, now())
        val snapshot = online.createSnapshot(DataSnapshot.SaveCause.API)
        val husk = api.plugin
        val captured = snapshot.timestamp.toInstant()
        val safeAt = Instant.ofEpochSecond(lastSqlSecond(captured) + 1)
        val clock = now
        return waitForSqlSecond(player, target, captured, safeAt).thenCompose {
            worker.submit {
                check(target.current()) { "Construction return session retired" }
                val expected = payload(snapshot, husk)
                check(!snapshot.isPinned && expected.get(RETURN_KEY.toString())?.asString == wire && hasInventory(expected)) {
                    "HuskSync did not capture the construction return with its inventory"
                }
                // addSnapshot rotates a previous row BEFORE INSERT and can swallow a failed write.
                // Leave up to one extra unpinned row for the next standard world/quit rotation.
                check(target.available(captured) && clock() >= safeAt && target.current()) {
                    "Construction return is waiting for a stable HuskSync checkpoint"
                }
                target.database.addSnapshotWithoutRotation(target.account, snapshot)
                // A newer transfer, a swallowed INSERT or a modified row cannot acknowledge us.
                val latest = target.database.getLatestSnapshot(target.account).orElse(null)
                check(latest != null && latest.id == snapshot.id && payload(latest, husk) == expected &&
                    clock() >= safeAt && target.current()) {
                    "HuskSync construction return has no exact durable payload readback"
                }
            }
        }
    }

    /**
     * Once inside the vendor INSERT we cannot revoke it, even at death or quit. Start it only
     * after its latest possible SQL second, so a newly captured disconnect always sorts ahead.
     * Paper owns just the timer. Other accounts can use the profile worker for the whole wait.
     */
    private fun waitForSqlSecond(
        player: Player, target: Target, captured: Instant, safeAt: Instant,
    ): CompletableFuture<Unit> {
        val result = CompletableFuture<Unit>()
        waiting += result
        result.whenComplete { _, _ -> waiting.remove(result) }
        val started = System.nanoTime()
        fun checkTime() {
            try {
                check(target.current() && current(player)) { "Construction return session retired" }
                val time = now()
                if (time >= safeAt) {
                    result.complete(Unit)
                    return
                }
                // Catch-up ticks may arrive early. Never trust a tick count as a wall clock,
                // and don't hold a claim indefinitely if the clock freezes or moves backwards.
                check(time >= captured && System.nanoTime() - started < 5_000_000_000L) {
                    "Construction return clock moved backwards or stalled"
                }
                val millis = safeAt.toEpochMilli() - time.toEpochMilli()
                val ticks = (millis + TickConstants.TICK_MS - 1) / TickConstants.TICK_MS
                check(tasks.runLater(ticks, ::checkTime) != null) { "Construction return timer retired" }
            } catch (failure: Exception) {
                result.completeExceptionally(failure)
            } catch (failure: LinkageError) {
                result.completeExceptionally(failure)
            }
        }
        checkTime()
        return result
    }

    override fun close() {
        super.close()
        open.set(false)
        try {
            tasks.close()
        } finally {
            waiting.toList().forEach { it.completeExceptionally(IllegalStateException("Construction return timer retired")) }
            // A module reload replaces the worker, not the live players' sync evidence.
            // A full plugin stop may already have removed this plugin's own event handlers.
            if (!plugin.isEnabled) ReturnSessions.uninstall()
        }
    }

    private fun receipts(user: BukkitUser): Map<String, UUID> {
        val current = user.customDataStore[RETURN_KEY] ?: return emptyMap()
        val wire = ReturnSerializer.serialize(current)
        require(wire.length in 1..MAX_SOURCES * 102)
        val marks = mutableMapOf<String, UUID>()
        for (pair in wire.split(',')) {
            val id = pair.substringBefore('=')
            require(BuilderBookInstance.SERVER_NAME.matches(id) && id !in marks)
            marks[id] = builderReturnUuid(pair.substringAfter('=', ""))
        }
        require(marks.size <= MAX_SOURCES && (source in marks || marks.size < MAX_SOURCES))
        return marks
    }

    companion object {
        private const val MAX_SOURCES = 32

        /** PreSync exposes only Packed. Use the same version-aware decoder that HuskSync
         * calls on its async apply path, for the single inventory field. Never apply it. */
        fun decodedInventory(value: DataSnapshot.Packed, husk: HuskSync): Boolean {
            if (value.isInvalid) return false
            val data = payload(value, husk)
            if (!hasInventory(data)) return false
            val wire = data.get(Identifier.INVENTORY.toString()).asString
            return husk.deserializeData(Identifier.INVENTORY, wire, value.minecraftVersion) is Data.Items.Inventory
        }

        private fun hasInventory(data: JsonObject): Boolean {
            val value = data.get(Identifier.INVENTORY.toString()) ?: return false
            return value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isNotBlank()
        }

        private fun payload(value: DataSnapshot.Packed, husk: HuskSync): JsonObject {
            check(!value.isInvalid) { "Invalid HuskSync construction return snapshot" }
            return checkNotNull(JsonParser.parseString(value.asJson(husk)).asJsonObject.getAsJsonObject("data"))
        }
    }
}

// DATETIME(0) may truncate or round. Also allow a millisecond of driver rounding.
private fun lastSqlSecond(time: Instant) = time.plusMillis(501).epochSecond

// Both backends must register the same key. HuskSync drops unregistered custom identifiers
// and player PDC synchronization is disabled. Preserve all other sources on every update.
private val RETURN_KEY: Identifier = Identifier.from("arc", "builder_returns")
private const val PREFIX = "arc-builder-returns-v1:"

private class ReturnData(private val wire: String) : Data {
    override fun apply(holder: UserDataHolder, plugin: HuskSync) { holder.customDataStore[RETURN_KEY] = this }
    override fun toString() = PREFIX + wire
}

/** Retain unknown/malformed values unchanged in vendor saves. Only that player's claim stops. */
private object ReturnSerializer : Serializer<Data> {
    override fun deserialize(value: String): Data = ReturnData(value)
    override fun serialize(value: Data): String {
        val raw = value.toString()
        require(raw.startsWith(PREFIX)) { "Unexpected construction receipt type" }
        return raw.removePrefix(PREFIX)
    }
}

/** Contains no Bukkit references. A new session cannot reactivate a retired worker target. */
private class ReturnSession(
    private val decoded: CompletableFuture<Boolean>? = null,
    var nativeSecond: Long = Long.MIN_VALUE,
) {
    @Volatile var active = false
    @Volatile var confirmed = false
    @Volatile var firstSave: UUID? = null
    @Volatile var revision = 0L

    fun ready() = active && (decoded == null || (!decoded.isCompletedExceptionally && decoded.getNow(false)))
}

/**
 * HuskSync owns in-flight captures even across a Builder runtime reload. Keep one listener
 * on ArcBuilder's plugin lifecycle. The weak validation lane is rebound on reload. Events are on
 * Paper. The worker sees only the detached state for the exact connection it captured.
 */
private object ReturnSessions : Listener {
    private val sessions = IdentityHashMap<Player, ReturnSession>()
    private val captures = WeakHashMap<Player, Instant>()
    private var ownerName: String? = null
    private var lane = WeakReference<BoundedAsyncExecutor>(null)

    fun install(owner: Plugin, worker: BoundedAsyncExecutor) {
        if (HandlerList.getRegisteredListeners(owner).none { it.listener === this }) {
            uninstall()
            ownerName = owner.name
            owner.server.pluginManager.registerEvents(this, owner)
        }
        lane = WeakReference(worker)
    }

    fun uninstall() {
        ownerName = null
        lane.clear()
        sessions.values.forEach { it.active = false }
        sessions.clear()
        captures.clear()
        HandlerList.unregisterAll(this)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun disabled(event: PluginDisableEvent) {
        if (event.plugin.name == "HuskSync" || event.plugin.name == ownerName) uninstall()
    }

    fun active(player: Player) = sessions[player]?.takeIf(ReturnSession::ready)
    fun captured(player: Player, time: Instant) {
        captures.remove(player)
        captures[player] = time
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun syncing(event: BukkitPreSyncEvent) {
        val user = event.user as? BukkitUser ?: return
        val player = user.player
        if (player.server.getPlayer(player.uniqueId) !== player) return
        val snapshot = event.data
        val husk = event.plugin
        val decoded = lane.get()?.submit { BuilderReturnPersistenceHuskSync.decodedInventory(snapshot, husk) }
            ?: CompletableFuture.completedFuture(false)
        sessions.put(player, ReturnSession(decoded, lastSqlSecond(snapshot.timestamp.toInstant())))?.active = false
        // The vendor cache is keyed by UUID, and an incoming snapshot without custom data
        // otherwise inherits the old session's receipt. Only the incoming copy is evidence.
        user.customDataStore.remove(RETURN_KEY)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun synced(event: BukkitSyncCompleteEvent) {
        val user = event.user as? BukkitUser ?: return
        val player = user.player
        if (!player.isOnline || player.server.getPlayer(player.uniqueId) !== player) return
        val applying = sessions[player]
        if (applying?.active == true) return
        // 4.1 reports NEW_USER even after a swallowed SQL read failure. Without a PreSync
        // payload, require a subsequent normal save from this connection and SQL proof.
        if (applying == null && user.customDataStore.containsKey(RETURN_KEY)) return
        val session = applying ?: ReturnSession().also { sessions[player] = it }
        session.confirmed = applying != null
        session.active = true
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun leaving(event: PlayerQuitEvent) { sessions.remove(event.player)?.active = false }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun died(event: PlayerDeathEvent) {
        val session = sessions[event.entity] ?: return
        session.revision++
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun saving(event: BukkitDataSaveEvent) {
        if (event.saveCause.name() != DataSnapshot.SaveCause.WORLD_SAVE.name()) return
        val player = (event.user as? BukkitUser)?.player ?: return
        val fence = captures[player] ?: return
        if (event.data.timestamp.toInstant().isBefore(fence)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun savingProfile(event: BukkitDataSaveEvent) {
        val player = (event.user as? BukkitUser)?.player ?: return
        val session = sessions[player] ?: return
        if (!session.active) return
        session.revision++
        session.nativeSecond = maxOf(session.nativeSecond, lastSqlSecond(event.data.timestamp.toInstant()))
        if (!session.confirmed && event.saveCause.name() == DataSnapshot.SaveCause.WORLD_SAVE.name()) {
            session.firstSave = event.data.id
        }
    }
}
