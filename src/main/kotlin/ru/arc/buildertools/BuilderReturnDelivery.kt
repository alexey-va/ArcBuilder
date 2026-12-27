package ru.arc.buildertools

import org.bukkit.GameMode
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import java.util.UUID

/** Storage slots only. No cursor, armour, off-hand, ender chest, ground or neighbour inventory. */
internal class BuilderReturnPlan private constructor(
    val claim: BuilderReturnClaim,
    private val before: List<ItemStack?>,
    private val after: List<ItemStack?>,
) {
    fun unchanged(player: Player) = snapshot(player) == before

    fun deliver(player: Player) {
        check(unchanged(player))
        player.inventory.storageContents = after.map { it?.clone() }.toTypedArray()
        check(snapshot(player) == after) { "Construction return inventory readback differs" }
    }

    companion object {
        private fun snapshot(player: Player) = player.inventory.storageContents.map { stack ->
            stack?.takeUnless { it.type.isAir }?.clone()
        }

        fun prepare(player: Player, box: BuilderReturnBox): BuilderReturnPlan? {
            require(player.uniqueId == box.owner && box.pending == null)
            val before = snapshot(player)
            val after = before.map { it?.clone() }.toMutableList()
            val portion = mutableListOf<BuilderItemAmount>()
            for (item in box.stock) {
                if (portion.size >= 36) break
                // A full bag can still fit a later partial stack. Avoid decoding every
                // variant of an item that has no possible slot.
                if (after.none { it == null || it.amount < it.maxStackSize && it.type.key.toString() == item.materialKey }) continue
                val (prototype, requested) = BuilderItemCodec.decode(item)
                require(!prototype.type.isAir && prototype.type.key.toString() == item.materialKey)
                val left = BuilderConstructionResources.insertAvailable(after, prototype, requested)
                if (left < requested) portion += item.copy(amount = requested - left)
            }
            if (portion.isEmpty()) return null
            return BuilderReturnPlan(BuilderReturnClaim(UUID.randomUUID(), portion), before, after)
        }
    }
}

/**
 * The storage executor owns the journal, Paper owns the player. Between those two
 * boundaries only a reservation moves. A failed native acknowledgement is reconciled
 * by exact token, never by inferring delivery from item counts.
 */
internal class BuilderReturnDelivery(
    private val store: BuilderReturnStore,
    private val scope: LifecycleTaskScope,
    private val worker: BoundedAsyncExecutor,
    private val persistence: BuilderReturnPersistence,
    private val lookup: (UUID) -> Player?,
    private val eligible: (UUID) -> Boolean,
    private val message: (Player, String, Long) -> Unit,
    private val report: (UUID, Throwable) -> Unit,
    private val profileWorker: BoundedAsyncExecutor = worker,
) : AutoCloseable {
    private class Attempt(val claim: BuilderReturnClaim, var started: Boolean, var interrupted: Boolean = false)
    private val attempts = mutableMapOf<UUID, Attempt>()
    private val scheduled = mutableMapOf<UUID, Any>()
    @Volatile private var closed = false
    val inFlight get() = attempts.size
    fun busy(id: UUID): Boolean = attempts.containsKey(id)
    fun count(owner: UUID) = store.current(owner)?.count ?: 0L

    private fun current(player: Player) =
        !closed && player.isOnline && !player.isDead && lookup(player.uniqueId) === player

    private fun ready(player: Player) = current(player) && player.gameMode != GameMode.SPECTATOR &&
        eligible(player.uniqueId) && persistence.ready(player)

    fun interrupt(id: UUID, retiring: Boolean = false) {
        attempts[id]?.interrupted = true
        if (retiring) scheduled.remove(id)
        else if (attempts[id]?.started == false) lookup(id)?.let(::schedule)
    }

    /** Join, respawn and project-stop notifications coalesce. Never follow a player into a new session. */
    fun schedule(player: Player) = request(player, repeatPreflight = true)

    private fun request(player: Player, repeatPreflight: Boolean) {
        if (closed) return
        val owner = player.uniqueId
        val box = store.current(owner) ?: return
        if (box.stock.isEmpty() && box.expiredNotice == 0L) return
        val token = Any()
        scheduled[owner] = token
        fun retry(remaining: Int) {
            if (scope.runLater(20L) {
                if (scheduled[owner] !== token) return@runLater
                if (current(player) && (!ready(player) || busy(owner)) && remaining > 0) {
                    retry(remaining - 1)
                    return@runLater
                }
                scheduled.remove(owner, token)
                if (current(player) && store.current(owner)?.let { it.count > 0 || it.expiredNotice > 0 } == true) {
                    collectReady(player, manual = false, repeatPreflight = repeatPreflight)
                }
            } == null) scheduled.remove(owner, token)
        }
        retry(29)
    }

    fun collect(player: Player, manual: Boolean = true) = collectReady(player, manual, repeatPreflight = false)

    private fun collectReady(player: Player, manual: Boolean, repeatPreflight: Boolean) {
        if (!current(player)) return
        val id = player.uniqueId
        if (manual) scheduled.remove(id)
        if (busy(id)) {
            if (manual) message(player, "busy", 0)
            return
        }
        if (!store.available(id) || !ready(player)) {
            message(player, "unavailable", 0)
            return
        }
        val box = store.current(id)
        if (box != null && box.expiredNotice > 0) {
            message(player, "expired", box.expiredNotice)
            worker.submit {
                store.update(id) { value ->
                    if (value.expiredNotice == box.expiredNotice) value.copy(expiredNotice = 0) else value
                }
            }.whenCompleteSync(scope) { _, failure -> if (failure != null) report(id, failure) }
        }
        if (box == null || box.stock.isEmpty()) {
            if (manual && (box?.expiredNotice ?: 0L) == 0L) message(player, "empty", 0)
            return
        }
        try {
            val claim = box.pending
            if (claim != null) {
                // A crash may have left the player saved and the chest unacknowledged.
                if (persistence.receipt(player) != claim.token) {
                    message(player, "held", claim.count)
                    return
                }
                val replay = Attempt(claim, started = true)
                attempts[id] = replay
                persist(player, replay)
                return
            }
            val plan = BuilderReturnPlan.prepare(player, box)
            if (plan == null) {
                message(player, "full", box.count)
                return
            }
            val canSave = persistence.beforeReservation(player)
            val attempt = Attempt(plan.claim, started = false)
            attempts[id] = attempt
            profileWorker.submit { canSave() }.thenCompose { permitted ->
                if (!permitted) return@thenCompose java.util.concurrent.CompletableFuture.completedFuture(null)
                worker.submit {
                    if (closed) return@submit null
                    store.update(id) { it.reserve(plan.claim) }
                }
            }.whenCompleteSync(scope) { saved, failure ->
                if (closed || attempts[id] !== attempt) return@whenCompleteSync
                // A fresh WORLD_SAVE can win the SQL second between scheduling and preflight.
                // Nothing was reserved or inserted. Retry once for this exact connection.
                if (failure == null && saved == null) {
                    attempts.remove(id, attempt)
                    if (current(player) && !attempt.interrupted) {
                        if (repeatPreflight) request(player, repeatPreflight = false)
                        else message(player, "unavailable", 0)
                    }
                    return@whenCompleteSync
                }
                if (failure != null || saved?.pending != plan.claim) {
                    failed(player, attempt, failure ?: IllegalStateException("Reservation readback differs"))
                    return@whenCompleteSync
                }
                try {
                    if (attempt.interrupted || !ready(player) || !plan.unchanged(player)) {
                        settle(player, attempt, delivered = false)
                        return@whenCompleteSync
                    }
                    attempt.started = true
                    plan.deliver(player)
                    persist(player, attempt)
                } catch (problem: Exception) {
                    if (!attempt.started) settle(player, attempt, delivered = false) else failed(player, attempt, problem)
                }
            }
        } catch (failure: Exception) {
            val attempt = attempts[id]
            if (attempt != null) failed(player, attempt, failure)
            else {
                report(id, failure)
                message(player, "unavailable", 0)
            }
        }
    }

    private fun persist(player: Player, attempt: Attempt) {
        persistence.persist(player, attempt.claim.token).whenCompleteSync(scope) { _, failure ->
            if (closed || attempts[player.uniqueId] !== attempt) return@whenCompleteSync
            if (failure == null) settle(player, attempt, delivered = true) else failed(player, attempt, failure)
        }
    }

    private fun settle(player: Player, attempt: Attempt, delivered: Boolean) {
        val id = player.uniqueId
        worker.submit { store.update(id) { it.settle(attempt.claim.token, delivered) } }
            .whenCompleteSync(scope) { box, failure ->
                if (closed || attempts[id] !== attempt) return@whenCompleteSync
                if (failure != null || box == null) {
                    failed(player, attempt, failure ?: IllegalStateException("Missing settlement"))
                    return@whenCompleteSync
                }
                attempts.remove(id)
                if (!current(player)) return@whenCompleteSync
                if (!delivered) {
                    if (!attempt.interrupted) message(player, "unavailable", 0)
                } else {
                    message(player, "received", attempt.claim.count)
                    if (box.count > 0) message(player, "remaining", box.count)
                }
            }
    }

    private fun failed(player: Player, attempt: Attempt, failure: Throwable) {
        attempts.remove(player.uniqueId, attempt)
        report(player.uniqueId, failure)
        if (current(player)) message(player, if (attempt.started) "held" else "unavailable", attempt.claim.count)
    }

    override fun close() {
        if (closed) return
        closed = true
        scheduled.clear()
        // Queued behind reserve on the same single worker. We can prove these never
        // reached a native write, even if the scope has already retired its callbacks.
        for ((id, attempt) in attempts) if (!attempt.started) {
            worker.submit {
                store.update(id) { box ->
                    if (box.pending?.token == attempt.claim.token) box.settle(attempt.claim.token, false) else box
                }
            }.whenComplete { _, failure -> if (failure != null) report(id, failure) }
        }
        attempts.clear()
        persistence.close()
    }
}
