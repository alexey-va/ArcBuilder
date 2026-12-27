package ru.arc.buildertools

import java.util.UUID

/**
 * Main-thread owner of the player and container leases used while a durable construction
 * project crosses a value-mutation commit boundary.
 *
 * Player inventory remains interactive: a changed snapshot naturally pauses
 * the project at WAITING_MATERIALS. Only exact external container sources are
 * isolated from concurrent players and automation.
 */
internal class BuilderConstructionPlayerLeases(
    private val operationLocks: BuilderOperationLocks,
) : AutoCloseable {
    private data class Lease(val playerId: UUID, val containerBlocks: Set<BuilderBlockPos>)

    private val leaseByProject = mutableMapOf<UUID, Lease>()
    private val projectByPlayer = mutableMapOf<UUID, UUID>()
    private val sourceOnly = mutableSetOf<UUID>()
    private var closed = false

    /**
     * Acquires the player lease for [projectId]. Re-acquiring the same
     * project/player pair is idempotent; every other project or an ordinary
     * builder operation keeps the acquisition rejected.
     */
    fun acquire(
        projectId: UUID,
        playerId: UUID,
        mutation: BuilderResourceMutation? = null,
    ): Boolean {
        if (closed) return false
        val containerBlocks = mutation?.sources.orEmpty()
            .flatMap(BuilderResourceInventoryMutation::containerBlocks)
            .toSet()
        val requested = Lease(playerId, containerBlocks)
        val existing = leaseByProject[projectId]
        if (existing != null) return existing == requested
        // Startup's global event barrier is not an inventory owner. Recovery
        // must install exact receipt leases before that barrier can be lifted.
        if (playerId in projectByPlayer || operationLocks.isPlayerLeaseHeld(playerId)) return false
        if (containerBlocks.isNotEmpty() && !operationLocks.tryResourceLock(projectId, containerBlocks)) {
            return false
        }

        leaseByProject[projectId] = requested
        projectByPlayer[playerId] = projectId
        sourceOnly.remove(projectId)
        return true
    }

    /**
     * Between callbacks a journal owns its exact container coordinates, never the player.
     * This also handles two receipts for one player in different world generations.
     */
    fun retainSources(projectId: UUID, mutation: BuilderResourceMutation?): Boolean {
        if (closed) return false
        val blocks = mutation?.sources.orEmpty().flatMap(BuilderResourceInventoryMutation::containerBlocks).toSet()
        val held = leaseByProject.remove(projectId)
        if (held != null) check(projectByPlayer.remove(held.playerId, projectId))
        if (blocks.isEmpty()) {
            if (sourceOnly.remove(projectId) || held?.containerBlocks?.isNotEmpty() == true) {
                operationLocks.unlockResources(projectId)
            }
            return true
        }
        if (!operationLocks.tryResourceLock(projectId, blocks)) return false
        sourceOnly.add(projectId)
        return true
    }

    /** Releases only the lease held by this exact construction project. */
    fun release(projectId: UUID) {
        val lease = leaseByProject.remove(projectId)
        if (lease != null) {
            check(projectByPlayer.remove(lease.playerId, projectId)) {
                "Builder construction player lease indexes diverged for $projectId"
            }
        }
        if (sourceOnly.remove(projectId) || lease != null) operationLocks.unlockResources(projectId)
    }

    /** Releases every currently held construction lease. Safe to repeat. */
    fun releaseAll() {
        leaseByProject.keys.toList().forEach(::release)
        sourceOnly.toList().forEach(::release)
    }

    override fun close() {
        if (closed) return
        closed = true
        releaseAll()
    }
}
