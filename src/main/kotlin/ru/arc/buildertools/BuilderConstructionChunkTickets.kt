package ru.arc.buildertools

import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.paper.chunk.PaperChunkKey
import ru.arc.paper.chunk.PaperChunkTicketAcquireResult
import ru.arc.paper.chunk.PaperChunkTicketAddResult
import ru.arc.paper.chunk.PaperChunkTicketBackend
import ru.arc.paper.chunk.PaperChunkTicketLease
import ru.arc.paper.chunk.PaperChunkTicketRegistry
import java.util.UUID
import java.util.concurrent.CancellationException

/**
 * A short, non-persistent hold on already loaded construction steps. Only a live owner
 * near the site can start or extend it. No inventory access or progress is authorized here.
 * The existing construction heartbeat and shutdown both run on the Paper thread.
 */
internal class BuilderConstructionChunkTickets(
    private val plugin: Plugin,
    private val isNearProject: (Player, BuilderConstructionProjectRecord) -> Boolean,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : AutoCloseable {
    private class Site(project: BuilderConstructionProjectRecord, val world: World, var lastSeen: Long) {
        val playerId = project.playerId
        val createdAt = project.createdAtMillis
        val worldId = world.uid
        val leases = linkedMapOf<PaperChunkKey, PaperChunkTicketLease>()
        var scanFrom = project.cursor
    }

    private val registry = PaperChunkTicketRegistry(LoadedSiteChunks(plugin))
    private val sites = mutableMapOf<UUID, Site>()
    private var nextSample = Long.MIN_VALUE
    private var nextWarning = Long.MIN_VALUE
    private var nextProject = 0
    private var closed = false

    fun tick(index: BuilderConstructionProjectIndex, enabled: Boolean = true) {
        if (closed) return
        check(plugin.server.isPrimaryThread) { "Construction chunk tickets require the Paper thread" }
        val now = clockMillis()
        // A journal readback can replace the immutable step list on every transition.
        // Progress should neither restart nor tear down a lease.
        sites.entries.removeIf { (id, site) ->
            val project = index.history[id]
            val retired = !enabled || now - site.lastSeen >= HOLD_MILLIS ||
                project == null || !eligible(project) || project.playerId != site.playerId ||
                project.createdAtMillis != site.createdAt ||
                project.steps.firstOrNull()?.change?.position?.worldId != site.worldId ||
                plugin.server.getWorld(site.worldId) !== site.world || site.world.uid != site.worldId
            if (retired) site.leases.values.forEach(::release)
            retired
        }
        if (!enabled || index.unfinishedCount == 0) {
            nextSample = Long.MIN_VALUE
            return
        }
        if (now < nextSample) return
        nextSample = now + SAMPLE_MILLIS
        val candidates = index.candidates(::eligible)
        var attempts = MAX_ATTEMPTS_PER_SAMPLE
        repeat(minOf(candidates.size, MAX_PROJECTS_PER_SAMPLE)) {
            if (nextProject >= candidates.size) nextProject = 0
            val project = candidates[nextProject++]
            try {
                attempts -= observe(project, now, attempts)
            } catch (failure: RuntimeException) {
                warn(failure)
            }
            if (attempts == 0) return
        }
    }

    private fun eligible(project: BuilderConstructionProjectRecord): Boolean =
        !project.terminal && project.state != BuilderConstructionProjectState.PAUSED &&
            project.state != BuilderConstructionProjectState.RECOVERY_REQUIRED

    private fun observe(project: BuilderConstructionProjectRecord, now: Long, budget: Int): Int {
        val player = plugin.server.getPlayer(project.playerId) ?: return 0
        if (player.uniqueId != project.playerId || !player.isOnline || player.isDead) return 0
        val worldId = project.steps.firstOrNull()?.change?.position?.worldId ?: return 0
        val world = plugin.server.getWorld(worldId) ?: return 0
        if (world.uid != worldId || player.world !== world || !isNearProject(player, project)) return 0
        val site = sites[project.projectId] ?: Site(project, world, now)
        site.lastSeen = now

        // Keep the current step first, then discover more of this exact plan in small slices.
        // A pending final delivery can already have its cursor at the end of the list.
        val cursor = minOf(project.cursor, project.steps.lastIndex)
        if (site.scanFrom !in cursor..project.steps.lastIndex) site.scanFrom = cursor
        val current = project.steps[cursor].change.position
        if (current.worldId != worldId) return 0
        val first = PaperChunkKey(worldId, current.x shr 4, current.z shr 4)
        if (site.leases.size == MAX_PER_PROJECT) {
            if (first in site.leases) return 0
            // Don't evict an existing hold repeatedly while the next step is unloaded.
            if (!world.hasLoadedTicketArea(first)) return 1
            site.leases.remove(site.leases.keys.first())?.let(::release)
        }
        val room = minOf(
            budget, MAX_PER_PROJECT - site.leases.size,
            MAX_TOTAL - registry.activeLeaseCount, MAX_TOTAL - registry.activeChunkCount,
        )
        if (room == 0) return 0
        val keys = linkedSetOf<PaperChunkKey>()
        if (first !in site.leases) keys += first
        val end = minOf(project.steps.size, site.scanFrom + MAX_STEPS_PER_SAMPLE)
        while (site.scanFrom < end && keys.size < room) {
            val pos = project.steps[site.scanFrom++].change.position
            if (pos.worldId != worldId) continue
            val key = PaperChunkKey(worldId, pos.x shr 4, pos.z shr 4)
            if (key !in site.leases) keys += key
        }
        for (key in keys) {
            when (val result = registry.acquire(key)) {
                is PaperChunkTicketAcquireResult.Acquired -> {
                    site.leases[key] = result.lease
                    sites[project.projectId] = site
                }
                is PaperChunkTicketAcquireResult.Failed -> warn(result.failure)
                PaperChunkTicketAcquireResult.WorldUnavailable, PaperChunkTicketAcquireResult.RegistryClosed -> Unit
            }
        }
        return keys.size
    }

    private fun release(lease: PaperChunkTicketLease) {
        try {
            lease.close()
        } catch (failure: RuntimeException) {
            // Core retains an unconfirmed removal for a final cleanup attempt on close.
            warn(failure)
        }
    }

    private fun warn(failure: Throwable) {
        if (failure !is RuntimeException || failure is CancellationException) throw failure
        val now = clockMillis()
        if (now < nextWarning) return
        nextWarning = now + 30_000L
        plugin.logger.warning("Builder construction chunk ticket failed (${BuilderToolsFailureType.of(failure)})")
    }

    override fun close() {
        check(plugin.server.isPrimaryThread) { "Construction chunk tickets require the Paper thread" }
        closed = true
        sites.clear()
        registry.close()
    }

    private companion object {
        const val HOLD_MILLIS = 120_000L
        const val SAMPLE_MILLIS = 500L
        const val MAX_PER_PROJECT = 16
        const val MAX_TOTAL = 64
        const val MAX_ATTEMPTS_PER_SAMPLE = 8
        const val MAX_PROJECTS_PER_SAMPLE = 32
        const val MAX_STEPS_PER_SAMPLE = 256
    }
}

// Paper 1.21.11 and Purpur 26.3 promote a plugin ticket from level 31 through FULL
// level 33. Check the two surrounding rings without placing any tickets on them.
private fun World.hasLoadedTicketArea(key: PaperChunkKey): Boolean {
    if (!isChunkLoaded(key.x, key.z)) return false
    for (x in key.x - 2..key.x + 2) for (z in key.z - 2..key.z + 2) {
        if ((x != key.x || z != key.z) && !isChunkLoaded(x, z)) return false
    }
    return true
}

/**
 * Core owns sharing and borrowed tickets. This adapter enforces loaded-only admission
 * and prevents a release in an unrelated incarnation of a world with the same UUID.
 */
private class LoadedSiteChunks(private val plugin: Plugin) : PaperChunkTicketBackend {
    private val owners = mutableMapOf<PaperChunkKey, World>()

    override fun add(key: PaperChunkKey): PaperChunkTicketAddResult {
        val world = plugin.server.getWorld(key.worldId)
        if (world == null || world.uid != key.worldId || !world.hasLoadedTicketArea(key)) {
            return PaperChunkTicketAddResult.WORLD_UNAVAILABLE
        }
        if (!world.addPluginChunkTicket(key.x, key.z, plugin)) return PaperChunkTicketAddResult.ALREADY_PRESENT
        owners[key] = world
        return PaperChunkTicketAddResult.ADDED
    }

    override fun remove(key: PaperChunkKey): Boolean {
        val world = owners[key] ?: return true
        if (plugin.server.getWorld(key.worldId) === world && world.uid == key.worldId &&
            !world.removePluginChunkTicket(key.x, key.z, plugin) && plugin in world.getPluginChunkTickets(key.x, key.z)
        ) return false
        owners.remove(key)
        return true
    }
}
