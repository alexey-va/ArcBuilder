package ru.arc.buildertools

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.netty.channel.ChannelHelper
import com.github.retrooper.packetevents.protocol.entity.data.EntityData
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes
import com.github.retrooper.packetevents.util.Quaternion4f
import com.github.retrooper.packetevents.util.Vector3d
import com.github.retrooper.packetevents.util.Vector3f
import com.github.retrooper.packetevents.wrapper.PacketWrapper
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity
import io.github.retrooper.packetevents.util.SpigotConversionUtil
import org.bukkit.World
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.paper.api.VisualPacketAdmission
import ru.arc.paper.packet.PaperVisualPackets
import ru.arc.paper.packet.nextPacketEntityId
import java.lang.ref.WeakReference
import java.util.Optional
import java.util.WeakHashMap
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Level
import java.util.logging.Logger

/** Main-thread snapshot used to render one client-only BlockDisplay. */
internal data class BuilderPacketDisplay(
    val entityId: Int,
    val uuid: UUID,
    val x: Double,
    val y: Double,
    val z: Double,
    val blockStateId: Int,
    val scaleX: Float,
    val scaleY: Float,
    val scaleZ: Float,
    val translateX: Float,
    val translateY: Float,
    val translateZ: Float,
    val glowRgb: Int,
    val viewRange: Float,
    val glowing: Boolean = true,
    val bookPreview: Boolean = false,
)

/** Packet-only replacement for the native preview entity lifecycle. */
internal interface BuilderPreviewPacketTransport : AutoCloseable {
    /** Must be called on the Bukkit thread because PacketEvents reads server registries. */
    fun blockStateId(blockData: BlockData): Int

    /** IDs are allocated by the caller on the Bukkit thread and never become server entities. */
    fun nextEntityId(world: World): Int

    /** Captures the current player channel; all later calls use only that channel snapshot. */
    fun connection(player: Player): BuilderPreviewConnection?

    /** Independent TARGET + ASSIST stream: at most two twelve-edge frames share one budget admission. */
    fun targetConnection(player: Player): BuilderPreviewConnection?

    /** Called once at the start of each Paper tick, independently of the movement refresh rate. */
    fun onServerTick() = Unit
    fun forget(player: Player) = Unit
    /** Completion means terminal packet cleanup, not merely scheduling it. */
    fun closeAsync(): CompletableFuture<Void> { close(); return CompletableFuture.completedFuture(null) }
    override fun close() = Unit
}

internal interface BuilderPreviewConnection {
    /** Reference-stable for one channel attachment; changes after a reconnect. */
    val identity: Any

    /** Replaces the queued target state; intermediate snapshots are intentionally discarded. */
    fun submit(desired: List<BuilderPacketDisplay>, forceResetIds: Set<Int> = emptySet())

    /** Exact current compact frame was admitted and flushed to Netty; never a client acknowledgement. */
    fun isAdmitted(desired: List<BuilderPacketDisplay>): Boolean = false

    /** The caller supplies its visible subset of the latest submission, excluding unrelated scenes. */
    fun isSettled(required: Collection<BuilderPacketDisplay>): Boolean = required.isNotEmpty()
}

/** Narrow event-loop seam for exercising coalescing and retries without a live Netty connection. */
internal interface BuilderPreviewPacketGateway {
    fun isOpen(channel: Any): Boolean
    fun execute(channel: Any, task: () -> Unit)
    fun retry(channel: Any, task: () -> Unit)
    fun display(channel: Any, display: BuilderPacketDisplay): VisualPacketAdmission
    fun update(channel: Any, previous: BuilderPacketDisplay, display: BuilderPacketDisplay): VisualPacketAdmission
    fun frame(channel: Any, previous: List<BuilderPacketDisplay>, desired: List<BuilderPacketDisplay>,
        forceResetIds: Set<Int>): VisualPacketAdmission
    fun glow(channel: Any, display: BuilderPacketDisplay): VisualPacketAdmission
    fun destroy(channel: Any, entityIds: List<Int>): VisualPacketAdmission
    fun flush(channel: Any)
}

/** PacketEvents wrapper encoder routed through ARC's shared visual budget. */
internal class PaperBuilderPreviewPacketGateway(
    plugin: Plugin,
) : BuilderPreviewPacketGateway {
    private val packets = PaperVisualPackets(plugin, "preview-window")

    override fun isOpen(channel: Any) = ChannelHelper.isOpen(channel)

    override fun execute(channel: Any, task: () -> Unit) {
        ChannelHelper.runInEventLoop(channel) { task() }
    }

    override fun retry(channel: Any, task: () -> Unit) {
        PaperVisualPackets.retry(channel, task)
    }

    override fun display(channel: Any, display: BuilderPacketDisplay): VisualPacketAdmission =
        packets.write(channel, builderDisplayPacketTransaction(display))

    override fun update(channel: Any, previous: BuilderPacketDisplay, display: BuilderPacketDisplay): VisualPacketAdmission =
        packets.write(channel, builderDisplayUpdatePacketTransaction(previous, display))

    override fun frame(channel: Any, previous: List<BuilderPacketDisplay>, desired: List<BuilderPacketDisplay>,
        forceResetIds: Set<Int>): VisualPacketAdmission {
        val transaction = builderDisplayFramePacketTransaction(previous, desired, forceResetIds)
        if (transaction.isEmpty()) return VisualPacketAdmission.ALLOWED
        // A mixed removal/replacement must pay the ordinary budget for the whole transaction.
        return packets.write(channel, transaction, cleanup = builderDisplayFrameIsCleanup(transaction))
    }

    override fun glow(channel: Any, display: BuilderPacketDisplay): VisualPacketAdmission =
        packets.write(channel, builderDisplayGlowTransaction(display))

    override fun destroy(channel: Any, entityIds: List<Int>): VisualPacketAdmission =
        packets.write(channel, listOf(WrapperPlayServerDestroyEntities(*entityIds.toIntArray())), cleanup = true)

    override fun flush(channel: Any) {
        ChannelHelper.flush(channel)
    }

}

/** One budget admission always contains both packets needed to make the display usable. */
internal fun builderDisplayPacketTransaction(display: BuilderPacketDisplay): List<PacketWrapper<*>> = listOf(
    WrapperPlayServerSpawnEntity(
        display.entityId,
        Optional.of(display.uuid),
        EntityTypes.BLOCK_DISPLAY,
        Vector3d(display.x, display.y, display.z),
        0f,
        0f,
        0f,
        0,
        Optional.empty(),
    ),
    WrapperPlayServerEntityMetadata(
        display.entityId,
        builderDisplayMetadata(display),
    ),
)

/** PE 2.12.1 / MC 1.21.11: an admitted move updates the existing entity without a cleanup gap. */
internal fun builderDisplayUpdatePacketTransaction(
    previous: BuilderPacketDisplay,
    display: BuilderPacketDisplay,
): List<PacketWrapper<*>> {
    require(previous.entityId == display.entityId && previous.uuid == display.uuid) { "Display identity changed" }
    return buildList {
        val metadata = builderDisplayMetadata(display, previous)
        if (metadata.isNotEmpty()) add(WrapperPlayServerEntityMetadata(display.entityId, metadata))
        if (display.movedFrom(previous)) {
            // The pinned wrapper encodes absolute position, zero velocity and RelativeFlag.NONE.
            add(WrapperPlayServerEntityTeleport(display.entityId, Vector3d(display.x, display.y, display.z), 0f, 0f, false))
        }
    }
}

internal const val MAX_COMPACT_PREVIEW_DISPLAYS = 24
private const val MAX_PREVIEW_RATE_DEFERRALS_PER_DRAIN = 8
private const val BOOK_PREVIEW_PACKETS_PER_TICK = 160

private fun BuilderPacketDisplay.movedFrom(previous: BuilderPacketDisplay) =
    previous.x != x || previous.y != y || previous.z != z

/** Spawns include initial metadata. A move needs a second packet only if metadata also changed. */
private fun BuilderPacketDisplay.bookPacketCount(previous: BuilderPacketDisplay?): Int = when {
    !bookPreview -> 0
    previous == null -> 2
    !movedFrom(previous) || previous.copy(x = x, y = y, z = z) == this -> 1
    else -> 2
}

internal fun builderDisplayFrameIsCleanup(transaction: List<PacketWrapper<*>>): Boolean =
    transaction.all { it is WrapperPlayServerDestroyEntities }

/** One bounded budget admission for TARGET + ASSIST; ordinary bulk previews never use this path. */
internal fun builderDisplayFramePacketTransaction(
    previous: List<BuilderPacketDisplay>,
    desired: List<BuilderPacketDisplay>,
    forceResetIds: Set<Int>,
): List<PacketWrapper<*>> {
    require(previous.size <= MAX_COMPACT_PREVIEW_DISPLAYS && desired.size <= MAX_COMPACT_PREVIEW_DISPLAYS)
    require(forceResetIds.size <= MAX_COMPACT_PREVIEW_DISPLAYS * 2)
    val before = previous.associateBy(BuilderPacketDisplay::entityId)
    val after = desired.associateBy(BuilderPacketDisplay::entityId)
    require(before.size == previous.size && after.size == desired.size) { "Duplicate compact display IDs" }
    val reset = forceResetIds.toMutableSet()
    before.forEach { (id, display) ->
        if (after[id]?.uuid != display.uuid) reset += id
    }
    return buildList {
        if (reset.isNotEmpty()) add(WrapperPlayServerDestroyEntities(*reset.toIntArray()))
        desired.forEach { display ->
            val old = before[display.entityId]
            if (old == null || display.entityId in reset) addAll(builderDisplayPacketTransaction(display))
            else addAll(builderDisplayUpdatePacketTransaction(old, display))
        }
    }
}

private fun builderDisplayMetadata(
    display: BuilderPacketDisplay,
    previous: BuilderPacketDisplay? = null,
): List<EntityData<*>> = buildList {
    if (previous == null || previous.glowing != display.glowing) {
        add(EntityData(0, EntityDataTypes.BYTE, if (display.glowing) GLOWING_FLAG else 0.toByte()))
    }
    val translationChanged = previous == null || previous.translateX != display.translateX ||
        previous.translateY != display.translateY || previous.translateZ != display.translateZ
    val scaleChanged = previous == null || previous.scaleX != display.scaleX ||
        previous.scaleY != display.scaleY || previous.scaleZ != display.scaleZ
    // Native cells snap to their exact voxel. Reset the transform start when a transform changes.
    if (translationChanged || scaleChanged) add(EntityData(8, EntityDataTypes.INT, 0))
    if (previous == null) {
        add(EntityData(9, EntityDataTypes.INT, 0))
        add(EntityData(10, EntityDataTypes.INT, 0))
    }
    if (translationChanged) {
        add(EntityData(11, EntityDataTypes.VECTOR3F, Vector3f(display.translateX, display.translateY, display.translateZ)))
    }
    if (scaleChanged) add(EntityData(12, EntityDataTypes.VECTOR3F, Vector3f(display.scaleX, display.scaleY, display.scaleZ)))
    if (previous == null) {
        add(EntityData(13, EntityDataTypes.QUATERNION, Quaternion4f(0f, 0f, 0f, 1f)))
        add(EntityData(14, EntityDataTypes.QUATERNION, Quaternion4f(0f, 0f, 0f, 1f)))
        add(EntityData(16, EntityDataTypes.INT, FULL_BRIGHTNESS))
    }
    if (previous == null || previous.viewRange != display.viewRange) add(EntityData(17, EntityDataTypes.FLOAT, display.viewRange))
    if (previous == null || previous.glowRgb != display.glowRgb) add(EntityData(22, EntityDataTypes.INT, display.glowRgb))
    if (previous == null || previous.blockStateId != display.blockStateId) {
        add(EntityData(23, EntityDataTypes.BLOCK_STATE, display.blockStateId))
    }
}

private const val FULL_BRIGHTNESS = 0xF000F0
private val GLOWING_FLAG = 0x40.toByte()

/** Metadata-only update for an existing BlockDisplay; position, color and ID stay stable. */
internal fun builderDisplayGlowTransaction(display: BuilderPacketDisplay): List<PacketWrapper<*>> = listOf(
    WrapperPlayServerEntityMetadata(
        display.entityId,
        listOf(EntityData(0, EntityDataTypes.BYTE, if (display.glowing) GLOWING_FLAG else 0.toByte())),
    ),
)

/** Paper publishes tick boundaries. Netty parks at most one continuation per busy connection. */
internal class BuilderBookPreviewTicks {
    @Volatile var current = 0L
        private set
    private var waiting = linkedSetOf<BuilderPacketAttachment>()

    @Synchronized fun awaitNext(attachment: BuilderPacketAttachment, tick: Long): Boolean {
        if (current != tick) return false
        waiting.add(attachment)
        return true
    }

    @Synchronized fun cancel(attachment: BuilderPacketAttachment) { waiting.remove(attachment) }
    @Synchronized fun hasPending(): Boolean = waiting.isNotEmpty()

    fun advance() {
        val previous: Long
        val ready: Set<BuilderPacketAttachment>
        synchronized(this) {
            previous = current++
            if (waiting.isEmpty()) return
            ready = waiting
            waiting = linkedSetOf()
        }
        // Never take an attachment lock or enqueue Netty work under the tick lock.
        ready.forEach { it.resumeBookPreview(previous) }
    }
}

/**
 * One connection's latest desired state and the entity snapshots whose packet
 * updates were admitted. All packet operations and admitted-state changes
 * happen on the captured channel's event loop.
 */
internal class BuilderPacketAttachment(
    channel: Any,
    private val gateway: BuilderPreviewPacketGateway,
    private val logger: Logger,
    private val compactFrames: Boolean = false,
    private val bookTicks: BuilderBookPreviewTicks = BuilderBookPreviewTicks(),
) : BuilderPreviewConnection {
    private val channelRef = WeakReference(channel)
    private val lock = Any()
    private var latestDesired = emptyList<BuilderPacketDisplay>()
    private var pendingResets = mutableListOf<Set<Int>>()
    @Volatile private var desiredRevision = 0L
    private var scheduled = false
    private var waitingBookTick: Long? = null
    @Volatile private var closed = false
    @Volatile private var terminated = false
    @Volatile private var retained = 0
    @Volatile private var frameReceipt: FrameReceipt? = null
    private val terminal = CompletableFuture<Void>()
    // Netty alone writes. Paper may read individual flushed poses while other books are loading.
    private val admitted: MutableMap<Int, BuilderPacketDisplay> =
        if (compactFrames) linkedMapOf() else ConcurrentHashMap()
    private val uncertain = linkedSetOf<Int>()
    private val forcedResetIds = linkedSetOf<Int>()
    @Volatile private var progressiveWork: ProgressiveWork? = null
    private var preferUpdate = true
    private var failureLogged = false
    // Event-loop state belongs to this connection, not to an individual desired revision.
    private var bookTick = bookTicks.current
    private var bookPacketsLeft = BOOK_PREVIEW_PACKETS_PER_TICK

    override val identity: Any = Any()

    private data class FrameReceipt(val revision: Long, val displays: List<BuilderPacketDisplay>)

    private class ProgressiveWork(
        val revision: Long,
        val desired: Map<Int, BuilderPacketDisplay>,
        @Volatile var staleIds: List<Int>,
        val updates: ArrayDeque<Int>,
        val spawns: ArrayDeque<Int>,
        var ordinaryLeft: Int,
    )

    fun accepts(channel: Any): Boolean = !closed && !terminated && channelRef.get() === channel

    internal fun retainedEntityCount(): Int = if (terminated) 0 else retained

    override fun isSettled(required: Collection<BuilderPacketDisplay>): Boolean {
        if (required.isEmpty()) return false
        val channel = channelRef.get() ?: return false
        if (!isOpen(channel)) return false
        val work = synchronized(lock) {
            if (closed || terminated || desiredRevision == 0L) return false
            if (!scheduled) return true
            // Until reset reconciliation finishes, an identical pose may belong to a discarded chunk.
            progressiveWork?.takeIf { it.revision == desiredRevision && it.staleIds.isEmpty() } ?: return false
        }
        // The snapshot is immutable. Never hold the submission lock while scanning a large house.
        if (!required.all { work.desired[it.entityId] == it && admitted[it.entityId] == it }) return false
        return !closed && !terminated && desiredRevision == work.revision && work.staleIds.isEmpty()
    }

    override fun isAdmitted(desired: List<BuilderPacketDisplay>): Boolean {
        if (!compactFrames || desired.isEmpty() || desired.size > MAX_COMPACT_PREVIEW_DISPLAYS) return false
        val channel = channelRef.get() ?: return false
        if (!isOpen(channel)) {
            frameReceipt = null
            return false
        }
        val receipt = frameReceipt ?: return false
        if (receipt.displays != desired) return false
        return synchronized(lock) {
            !closed && !terminated && frameReceipt === receipt && receipt.revision == desiredRevision && pendingResets.isEmpty()
        }
    }

    override fun submit(desired: List<BuilderPacketDisplay>, forceResetIds: Set<Int>) {
        synchronized(lock) {
            if (closed || terminated) return
            require(!compactFrames || desired.size <= MAX_COMPACT_PREVIEW_DISPLAYS) { "Compact preview exceeds 24 displays" }
            if (compactFrames && forceResetIds.isEmpty() && latestDesired == desired) return
            // Callers hand off detached collections and never mutate them afterwards.
            // The lock owns admission only; map/set aggregation belongs to Netty.
            latestDesired = if (compactFrames) java.util.List.copyOf(desired) else desired
            frameReceipt = null
            if (forceResetIds.isNotEmpty()) pendingResets.add(forceResetIds)
            desiredRevision++
            if (!requestDrain()) return
        }
        queue(retry = false)
    }

    /** Stops accepting scenes but leaves cleanup retries alive until the channel closes. */
    fun close() { closeAsync() }

    fun closeAsync(): CompletableFuture<Void> {
        val enqueue = synchronized(lock) {
            if (closed || terminated) false
            else {
                closed = true
                frameReceipt = null
                latestDesired = emptyList()
                desiredRevision++
                requestDrain()
            }
        }
        if (enqueue) queue(retry = false)
        return terminal.copy()
    }

    /** Under lock. Revisions and cleanup can interrupt a parked book, even after Paper stops ticking. */
    private fun requestDrain(): Boolean {
        if (scheduled && waitingBookTick == null) return false
        if (waitingBookTick != null) {
            bookTicks.cancel(this)
            waitingBookTick = null
        }
        scheduled = true
        return true
    }

    internal fun resumeBookPreview(previousTick: Long) {
        synchronized(lock) {
            if (waitingBookTick != previousTick || closed || terminated) return
            waitingBookTick = null
        }
        queue(retry = false)
    }

    private fun queue(retry: Boolean) {
        val channel = channelRef.get()
        if (channel == null || !isOpen(channel)) {
            terminate()
            return
        }
        try {
            if (retry) gateway.retry(channel) { drain() } else gateway.execute(channel) { drain() }
        } catch (failure: Exception) {
            if (!isOpen(channel)) {
                terminate()
            } else {
                logFailure(failure)
                if (retry) {
                    terminate(failure)
                } else {
                    try {
                        gateway.retry(channel) { drain() }
                    } catch (retryFailure: Exception) {
                        terminate(retryFailure)
                    }
                }
            }
        }
    }

    private fun drain() {
        val channel = channelRef.get()
        if (channel == null || !isOpen(channel)) {
            terminate()
            return
        }
        val (snapshot, revision, resets) = synchronized(lock) {
            Triple(latestDesired, desiredRevision, pendingResets).also { pendingResets = mutableListOf() }
        }
        resets.forEach(forcedResetIds::addAll)
        if (compactFrames) {
            drainCompact(channel, snapshot.associateBy(BuilderPacketDisplay::entityId), revision)
        } else {
            val work = progressiveWork?.takeIf { it.revision == revision } ?: prepareProgressive(snapshot, revision)
            drainProgressive(channel, work)
        }
    }

    private fun prepareProgressive(snapshot: List<BuilderPacketDisplay>, revision: Long): ProgressiveWork {
        val desired = snapshot.associateBy(BuilderPacketDisplay::entityId)
        val stale = linkedSetOf<Int>()
        admitted.forEach { (id, shown) -> if (!shown.hasSameIdentity(desired[id])) stale += id }
        stale += uncertain
        // A superseded book may have thousands of desired IDs that never reached the connection.
        forcedResetIds.removeIf { it !in admitted && it !in uncertain }
        stale += forcedResetIds
        val updates = linkedSetOf<Int>()
        val spawns = linkedSetOf<Int>()
        var ordinaryLeft = 0
        desired.forEach { (id, display) ->
            val shown = admitted[id]
            if (shown == null || id in stale) spawns += id
            else if (shown != display) updates += id
            else return@forEach
            if (!display.bookPreview) ordinaryLeft++
        }
        val work = ProgressiveWork(revision, desired, stale.toList(),
            retainPending(progressiveWork?.updates, updates), retainPending(progressiveWork?.spawns, spawns), ordinaryLeft)
        retained = desired.size + stale.count { it !in desired }
        progressiveWork = work
        return work
    }

    private fun retainPending(previous: ArrayDeque<Int>?, candidates: MutableSet<Int>): ArrayDeque<Int> {
        // Keep the surviving queue positions so new revisions cannot starve the tail.
        val next = ArrayDeque<Int>(candidates.size)
        previous?.forEach { id -> if (candidates.remove(id)) next.addLast(id) }
        next.addAll(candidates)
        return next
    }

    private fun drainProgressive(channel: Any, work: ProgressiveWork) {
        if (desiredRevision != work.revision) {
            finishDrain(work.revision, shouldRetry = false)
            return
        }
        // Do not add replacements until stale IDs have actually been cleaned up.
        if (work.staleIds.isNotEmpty()) {
            val admission = try {
                gateway.destroy(channel, work.staleIds).also {
                    if (it == VisualPacketAdmission.ALLOWED) gateway.flush(channel)
                }
            } catch (failure: Exception) {
                uncertain += work.staleIds
                logFailure(failure)
                if (!isOpen(channel)) terminate() else finishDrain(work.revision, shouldRetry = true)
                return
            }
            when (admission) {
                VisualPacketAdmission.ALLOWED -> {
                    work.staleIds.forEach { id ->
                        admitted.remove(id)
                        uncertain.remove(id)
                        forcedResetIds.remove(id)
                    }
                    work.staleIds = emptyList()
                    retained = work.desired.size
                }
                VisualPacketAdmission.CLOSED -> { terminate(); return }
                else -> {
                    finishDrain(work.revision, shouldRetry = true)
                    return
                }
            }
        }

        var updatesLeft = work.updates.size
        var spawnsLeft = work.spawns.size
        var deferralsLeft = MAX_PREVIEW_RATE_DEFERRALS_PER_DRAIN
        var exhaustedTick: Long? = null
        while (deferralsLeft > 0 && (updatesLeft > 0 || spawnsLeft > 0)) {
            if (desiredRevision != work.revision) break
            // Smaller updates can fit after a spawn denial. Rotate both queues and try each ID once per pass.
            val update = updatesLeft > 0 && (spawnsLeft == 0 || preferUpdate)
            val queue = if (update) work.updates else work.spawns
            if (update) updatesLeft-- else spawnsLeft--
            preferUpdate = !update
            val id = queue.removeFirst()
            val display = work.desired.getValue(id)
            val shown = admitted[id]
            val cost = display.bookPacketCount(shown)
            if (cost > 0 && cost > remainingBookPackets()) {
                exhaustedTick = bookTick
                // Skip the untouched book tail unless other layers still need this pass.
                if (work.ordinaryLeft == 0) {
                    queue.addFirst(id)
                    break
                }
                queue.addLast(id)
                continue
            }
            try {
                val admission = try {
                    when {
                        shown.isGlowOnlyUpdate(display) -> gateway.glow(channel, display)
                        shown != null -> gateway.update(channel, shown, display)
                        else -> gateway.display(channel, display)
                    }
                } finally {
                    // A write can cross a tick boundary or throw after a partial handoff.
                    if (cost > 0) bookPacketsLeft = remainingBookPackets() - cost
                }
                if (admission != VisualPacketAdmission.ALLOWED) bookPacketsLeft += cost
                when (admission) {
                    VisualPacketAdmission.ALLOWED -> {
                        gateway.flush(channel)
                        admitted[id] = display
                        if (!display.bookPreview) work.ordinaryLeft--
                    }
                    VisualPacketAdmission.VIEWER_RATE, VisualPacketAdmission.SERVER_RATE -> {
                        queue.addLast(id)
                        deferralsLeft--
                    }
                    VisualPacketAdmission.CHANNEL_BACKPRESSURE, VisualPacketAdmission.STARTING -> {
                        queue.addFirst(id)
                        exhaustedTick = null
                        break
                    }
                    VisualPacketAdmission.CLOSED -> { terminate(); return }
                }
            } catch (failure: Exception) {
                // A failed write may have reached the client; destroy before replaying this ID.
                uncertain += id
                work.staleIds = listOf(id)
                work.spawns.addLast(id)
                exhaustedTick = null
                logFailure(failure)
                if (!isOpen(channel)) { terminate(); return }
                break
            }
        }

        val shouldRetry = work.updates.isNotEmpty() || work.spawns.isNotEmpty()
        if (!shouldRetry) progressiveWork = null
        finishDrain(work.revision, shouldRetry, exhaustedTick)
    }

    private fun remainingBookPackets(): Int {
        val tick = bookTicks.current
        if (bookTick != tick) {
            bookTick = tick
            bookPacketsLeft = BOOK_PREVIEW_PACKETS_PER_TICK
        }
        return bookPacketsLeft
    }

    private fun drainCompact(channel: Any, desired: Map<Int, BuilderPacketDisplay>, revision: Long) {
        // After a write exception, first retire every possibly transferred ID. Retrying cleanup alone
        // bounds uncertain IDs to the preceding frame plus its one attempted replacement (at most 48).
        val recovering = uncertain.isNotEmpty()
        val target = if (recovering) emptyMap() else desired
        forcedResetIds.retainAll(admitted.keys + uncertain)
        val resets = forcedResetIds.toMutableSet()
        resets += uncertain
        var shouldRetry = recovering && desired.isNotEmpty()
        if (admitted != target || resets.isNotEmpty() ||
            (!recovering && target.isNotEmpty() && frameReceipt?.revision != revision)) {
            try {
                when (gateway.frame(channel, admitted.values.toList(), target.values.toList(), resets)) {
                    VisualPacketAdmission.ALLOWED -> {
                        gateway.flush(channel)
                        admitted.clear()
                        admitted.putAll(target)
                        uncertain.clear()
                        forcedResetIds.clear()
                        if (!recovering) synchronized(lock) {
                            if (!closed && !terminated && desiredRevision == revision && pendingResets.isEmpty()) {
                                frameReceipt = FrameReceipt(revision, java.util.List.copyOf(target.values))
                            }
                        }
                    }
                    VisualPacketAdmission.CLOSED -> { terminate(); return }
                    else -> shouldRetry = true
                }
            } catch (failure: Exception) {
                frameReceipt = null
                uncertain += admitted.keys
                uncertain += target.keys
                logFailure(failure)
                if (!isOpen(channel)) { terminate(); return }
                shouldRetry = true
            }
        } else forcedResetIds.clear()
        retained = (admitted.keys + uncertain + forcedResetIds + desired.keys).toSet().size
        finishDrain(revision, shouldRetry)
    }

    private fun finishDrain(revision: Long, shouldRetry: Boolean, exhaustedTick: Long? = null) {
        var complete = false
        val action = synchronized(lock) {
            when {
                terminated -> QueueAction.STOP
                desiredRevision != revision -> QueueAction.NOW
                shouldRetry && exhaustedTick != null -> {
                    if (bookTicks.awaitNext(this, exhaustedTick)) {
                        waitingBookTick = exhaustedTick
                        QueueAction.STOP
                    } else QueueAction.NOW
                }
                shouldRetry -> QueueAction.LATER
                else -> {
                    scheduled = false
                    complete = closed && admitted.isEmpty() && uncertain.isEmpty() && forcedResetIds.isEmpty()
                    QueueAction.STOP
                }
            }
        }
        if (complete) terminal.complete(null)
        when (action) {
            QueueAction.NOW -> queue(retry = false)
            QueueAction.LATER -> queue(retry = true)
            QueueAction.STOP -> Unit
        }
    }

    private fun isOpen(channel: Any): Boolean = try {
        gateway.isOpen(channel)
    } catch (_: Exception) {
        false
    }

    private fun terminate(failure: Throwable = IllegalStateException("Preview channel closed before cleanup was flushed")) {
        // No worker-held monitor or bulk clear on the calling/native thread.
        terminated = true
        frameReceipt = null
        terminal.completeExceptionally(failure)
    }

    private fun logFailure(failure: Exception) {
        synchronized(lock) {
            if (failureLogged) return
            failureLogged = true
        }
        logger.log(Level.WARNING, "ArcBuilder preview packet transaction failed; latest state will retry", failure)
    }

    private enum class QueueAction { NOW, LATER, STOP }

    private fun BuilderPacketDisplay?.hasSameIdentity(desired: BuilderPacketDisplay?): Boolean =
        this != null && desired != null && entityId == desired.entityId && uuid == desired.uuid

    private fun BuilderPacketDisplay?.isGlowOnlyUpdate(desired: BuilderPacketDisplay?): Boolean {
        val shown = this ?: return false
        val target = desired ?: return false
        if (shown.glowing == target.glowing) return false
        return shown.copy(glowing = target.glowing) == target
    }
}

internal class PacketEventsBuilderPreviewTransport(
    plugin: Plugin,
    private val logger: Logger = plugin.logger,
    private val gateway: BuilderPreviewPacketGateway = PaperBuilderPreviewPacketGateway(plugin),
) : BuilderPreviewPacketTransport {
    /* Weak keys keep one attachment per live Bukkit player without retaining disconnected players. */
    private var attachments = WeakHashMap<Player, BuilderPacketAttachment>()
    private var targetAttachments = WeakHashMap<Player, BuilderPacketAttachment>()
    private val bookTicks = BuilderBookPreviewTicks()
    private var closed = false
    private val terminal = CompletableFuture<Void>()
    private val retiring = AtomicInteger()
    @Volatile private var closeSubmitted = false
    private val terminalFailure = AtomicReference<Throwable?>()

    private fun retire(attachment: BuilderPacketAttachment) {
        retiring.incrementAndGet()
        val work = runCatching { attachment.closeAsync() }.getOrElse { CompletableFuture.failedFuture(it) }
        work.whenComplete { _, failure ->
            if (failure != null) terminalFailure.compareAndSet(null, failure)
            retiring.decrementAndGet()
            completeCloseIfDrained()
        }
    }

    private fun completeCloseIfDrained() {
        if (!closeSubmitted || retiring.get() != 0) return
        val failure = terminalFailure.get()
        if (failure == null) terminal.complete(null) else terminal.completeExceptionally(failure)
    }

    override fun blockStateId(blockData: BlockData): Int =
        SpigotConversionUtil.fromBukkitBlockData(blockData).globalId

    override fun nextEntityId(world: World): Int = nextPacketEntityId(world)

    override fun connection(player: Player): BuilderPreviewConnection? = capture(player, attachments)

    override fun targetConnection(player: Player): BuilderPreviewConnection? = capture(player, targetAttachments, compactFrames = true)

    override fun onServerTick() = bookTicks.advance()

    private fun capture(
        player: Player,
        owners: MutableMap<Player, BuilderPacketAttachment>,
        compactFrames: Boolean = false,
    ): BuilderPreviewConnection? {
        if (closed) return null
        val channel = PacketEvents.getAPI().playerManager.getChannel(player) ?: return null
        if (!gateway.isOpen(channel)) return null

        val current = owners[player]
        if (current != null && current.accepts(channel)) return current
        current?.let(::retire)
        return BuilderPacketAttachment(channel, gateway, logger, compactFrames, bookTicks).also { owners[player] = it }
    }

    override fun forget(player: Player) {
        attachments.remove(player)?.let(::retire)
        targetAttachments.remove(player)?.let(::retire)
    }

    override fun closeAsync(): CompletableFuture<Void> {
        if (closed) return terminal.copy()
        closed = true
        val remaining = attachments.values.toList() + targetAttachments.values.toList()
        attachments.clear()
        targetAttachments.clear()
        remaining.forEach(::retire)
        closeSubmitted = true
        completeCloseIfDrained()
        return terminal.copy()
    }

    override fun close() { closeAsync() }
}
