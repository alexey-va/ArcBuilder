package ru.arc.buildertools

import java.util.UUID
import java.util.function.LongPredicate
import kotlin.math.floor

/** Synchronous input only. Never retain the player-backed predicate in the scene or send it to Netty. */
internal class BuilderPacketViewer(
    val connection: BuilderPreviewConnection,
    val isChunkSent: LongPredicate,
)

/** Main-thread viewer state for one ephemeral preview, including client chunk eviction. */
internal class BuilderPacketScene : AutoCloseable {
    private data class Viewer(
        val connection: BuilderPreviewConnection,
        val desired: MutableMap<Int, BuilderPacketDisplay>,
    )

    private var viewers = mutableMapOf<UUID, Viewer>()

    fun settled(playerId: UUID, own: Collection<BuilderPacketDisplay>): Boolean {
        val viewer = viewers[playerId] ?: return false
        return viewer.connection.isSettled(own.filter { it.entityId in viewer.desired })
    }

    fun update(displays: Collection<BuilderPacketDisplay>, audience: Map<UUID, BuilderPacketViewer>) {
        (viewers.keys - audience.keys).forEach(::removeViewer)
        audience.forEach { (playerId, snapshot) ->
            var previous = viewers[playerId]
            if (previous != null && previous.connection.identity !== snapshot.connection.identity) {
                removeViewer(playerId)
                previous = null
            }
            // Adjacent preview blocks often share a chunk. Recheck even the same chunk on the next update.
            val desired = linkedMapOf<Int, BuilderPacketDisplay>()
            var checked = false
            var lastChunk = 0L
            var sent = false
            for (display in displays) {
                val chunk = display.chunkKey()
                if (!checked || chunk != lastChunk) {
                    sent = snapshot.isChunkSent.test(chunk)
                    checked = true
                    lastChunk = chunk
                }
                if (sent) desired[display.entityId] = display
            }
            val previousDesired = previous?.desired.orEmpty()
            if (previousDesired != desired) {
                val removedIds = previousDesired.keys - desired.keys
                snapshot.connection.submit(desired.values.toList(), removedIds)
            }
            viewers[playerId] = Viewer(snapshot.connection, desired)
        }
    }

    fun forgetChunk(playerId: UUID, chunkKey: Long) {
        val viewer = viewers[playerId] ?: return
        val forgotten = viewer.desired.values.mapNotNullTo(linkedSetOf()) {
            if (it.chunkKey() == chunkKey) it.entityId else null
        }
        if (forgotten.isEmpty()) return
        forgotten.forEach(viewer.desired::remove)
        viewer.connection.submit(viewer.desired.values.toList(), forgotten)
    }

    fun removeViewer(playerId: UUID) {
        val viewer = viewers.remove(playerId) ?: return
        if (viewer.desired.isNotEmpty()) viewer.connection.submit(emptyList(), viewer.desired.keys)
    }

    /** Detaches ownership immediately; callers advance one viewer per aggregate native step. */
    fun closeSteps(): Iterator<Unit> {
        val detached = viewers.values.iterator()
        viewers = mutableMapOf()
        return sequence {
            for (viewer in detached) {
                if (viewer.desired.isNotEmpty()) viewer.connection.submit(emptyList(), viewer.desired.keys)
                yield(Unit)
            }
        }.iterator()
    }

    override fun close() { closeSteps().forEachRemaining {} }
}

internal fun BuilderPacketDisplay.chunkKey(): Long {
    val chunkX = floor(x).toInt() shr 4
    val chunkZ = floor(z).toInt() shr 4
    return (chunkX.toLong() and 0xffffffffL) or (chunkZ.toLong() shl 32)
}
