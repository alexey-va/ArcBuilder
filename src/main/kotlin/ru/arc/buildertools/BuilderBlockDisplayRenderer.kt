package ru.arc.buildertools

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent
import com.destroystokyo.paper.event.server.ServerTickStartEvent
import io.papermc.paper.event.packet.PlayerChunkLoadEvent
import io.papermc.paper.event.packet.PlayerChunkUnloadEvent
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.java.JavaPlugin
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.title.Title
import ru.arc.autobuild.BuildBookPreviewBridge
import ru.arc.autobuild.BuildBookItems
import ru.arc.autobuild.ConstructionSite
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.ScheduledTask
import ru.arc.text.LocalizedMiniMessage
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.UUID
import java.util.PriorityQueue
import java.util.function.LongPredicate
import kotlin.math.floor

/**
 * Preview lifecycle boundary owned by the runtime.
 *
 * The Paper implementation sends client-only BlockDisplay packets. Native
 * clickable book panels have their own presentation owner.
 */
internal interface BuilderDisplayRenderer : BuildBookPreviewBridge, AutoCloseable {
    fun selection(player: Player, points: BuilderSelectionPoints, selection: BuilderSelection?)
    fun selectionTarget(player: Player, position: BuilderBlockPos?) = Unit
    fun clearSelectionTarget(playerId: UUID) = Unit
    fun placementAssist(player: Player, position: BuilderBlockPos, blocked: Boolean) = Unit
    fun placementAssistReady(player: Player, position: BuilderBlockPos, blocked: Boolean): Boolean = false
    fun clearPlacementAssist(playerId: UUID) = Unit
    fun layerPreview(player: Player, positions: List<BuilderBlockPos>, material: BlockData, face: BlockFace): Boolean = false
    fun clearLayerPreview(playerId: UUID) = Unit
    fun paste(player: Player, model: BuilderPastePreviewModel, anchor: BuilderBlockPos, displayed: (BuilderBlockPos) -> Unit) = Unit
    fun freezePaste(playerId: UUID) = Unit
    fun fixedPaste(player: Player, anchor: BuilderBlockPos) = Unit
    fun clearPaste(playerId: UUID) = Unit
    fun suppressSelectionGlow(playerId: UUID, suppressed: Boolean) = Unit
    fun clearSelection(playerId: UUID)
    fun plan(player: Player, plan: BuilderPlan)
    fun clearPlan(playerId: UUID)
    fun clearPlayer(playerId: UUID)
    fun syncBookViewer(viewer: Player) = Unit
    fun bookPlacementPending(site: ConstructionSite): Boolean = false
    fun closeAsync(): CompletableFuture<Void> { close(); return CompletableFuture.completedFuture(null) }
}

/** Keeps every small preview and turns large previews into a deterministic player-centred window. */
internal object BuilderPreviewWindow {
    private data class Candidate<T>(val index: Int, val value: T, val distanceSquared: Double)

    fun <T> nearest(
        values: List<T>,
        limit: Int,
        distanceSquared: (T) -> Double,
    ): List<T> {
        require(limit > 0)
        if (values.size <= limit) return values
        val order = compareBy<Candidate<T>>(Candidate<T>::distanceSquared).thenBy(Candidate<T>::index)
        val nearest = PriorityQueue(limit, order.reversed())
        values.forEachIndexed { index, value ->
            val distance = distanceSquared(value)
            // Equal distances keep the earlier schematic index already in the heap.
            if (nearest.size < limit || distance < nearest.peek().distanceSquared) {
                if (nearest.size == limit) nearest.remove()
                nearest.add(Candidate(index, value, distance))
            }
        }
        return nearest.sortedBy(Candidate<T>::index).map(Candidate<T>::value)
    }
}

internal data class BuilderPlanPreviewGeometry(
    val points: BuilderPreviewPointSnapshot,
    val bounds: List<BuilderDisplayEdge>,
) {
    companion object {
        fun create(changes: List<BuilderBlockChange>): BuilderPlanPreviewGeometry {
            val positions = changes.map(BuilderBlockChange::position)
            return BuilderPlanPreviewGeometry(
                BuilderPreviewPointSnapshot.copyOf(positions.map { BuilderPreviewPoint(it.x + .5, it.y + .5, it.z + .5) }),
                BuilderDisplayGeometry.bounds(positions),
            )
        }
    }
}

/** Client-only BlockDisplay scenes; world reads stay on the server thread. */
internal class BuilderBlockDisplayRenderer(
    private val plugin: JavaPlugin,
    private val maxPlanDisplays: Int,
    blockDisplayScale: Float,
    private val antiZFighting: Boolean,
    private val planDisplayRange: Double,
    private val guidancePeriodTicks: Long,
    private val messages: LocalizedMiniMessage,
    private val taskScope: LifecycleTaskScope,
    movementPeriodTicks: Long = 2L,
    private val packets: BuilderPreviewPacketTransport = PacketEventsBuilderPreviewTransport(plugin),
    private val chunkVisibility: (Player) -> LongPredicate = { viewer -> LongPredicate(viewer::isChunkSent) },
    planningTasks: BuilderPlanningTasks? = null,
    private val blockDataRotation: BuilderBlockDataRotation = PaperBuilderBlockDataRotation,
    private val worldBookControlsEnabled: Boolean = false,
) : BuilderDisplayRenderer, Listener {
    private enum class Layer(val compact: Boolean = false) {
        SELECTION, TARGET(true), ASSIST(true), WAND(true), PASTE, PASTE_ORIGIN, PLAN, BOOK
    }

    private data class DisplaySpec(
        val x: Double,
        val y: Double,
        val z: Double,
        val blockData: BlockData,
        val scaleX: Float = 1f,
        val scaleY: Float = 1f,
        val scaleZ: Float = 1f,
        val translateX: Float = 0f,
        val translateY: Float = 0f,
        val translateZ: Float = 0f,
        val glow: Color,
        val blockState: String = blockData.asString,
        val part: Int? = null,
        val opaqueCell: BuilderBlockPos? = null,
    ) {
        // Captured once on the owning thread; retained specs never read Bukkit to rebuild a key.
        val key: DisplayKey = part?.let { DisplayKey.Part(it) } ?: DisplayKey.Geometry(x, y, z, blockState, scaleX, scaleY, scaleZ,
            translateX, translateY, translateZ, glow.asRGB())
    }

    private sealed interface DisplayKey {
        data class Part(val index: Int) : DisplayKey
        data class Geometry(
            val x: Double,
            val y: Double,
            val z: Double,
            val blockState: String,
            val scaleX: Float,
            val scaleY: Float,
            val scaleZ: Float,
            val translateX: Float,
            val translateY: Float,
            val translateZ: Float,
            val glowRgb: Int,
        ) : DisplayKey
    }

    private data class Scene(
        val worldId: UUID,
        val entities: Map<DisplayKey, BuilderPacketDisplay>,
        val occlusion: BuilderBookOcclusion<DisplayKey>? = null,
    )
    private data class PreparedScene(
        val pending: List<DisplayKey>,
        val entities: MutableMap<DisplayKey, BuilderPacketDisplay>,
        val reuse: Map<DisplayKey, BuilderPacketDisplay>,
        val occlusion: BuilderBookOcclusion<DisplayKey>?,
    )
    private data class BookBlock(val blockData: BlockData) {
        val blockState = blockData.asString
        val opaque = BuilderBookOcclusion.fullCube(blockData)
    }
    private data class BookModel(val blocks: List<BookBlock>, val bounds: List<BuilderBlockPos>)
    private class PlanCalculation(val plan: BuilderPlan)
    private var scenes = mutableMapOf<Pair<UUID, Layer>, Scene>()
    private val assistTargets = mutableMapOf<UUID, Pair<BuilderBlockPos, Boolean>>()
    private val layerTargets = mutableMapOf<UUID, BuilderLayerPreview>()
    // The packet transport replaces one viewer's complete desired set. Keep its
    // chunk/reconnect lifecycle at that same boundary, across every visible layer.
    private val audiences = mutableMapOf<UUID, BuilderPacketScene>()
    private val bookEyes = mutableMapOf<UUID, BuilderBlockPos>()
    private val targetAudiences = mutableMapOf<UUID, BuilderPacketScene>()
    private var suppressedSelectionGlow = mutableSetOf<UUID>()
    private var movingPreviews = mutableMapOf<Pair<UUID, Layer>, MovingPreview>()
    private var pendingPlans = mutableMapOf<UUID, PlanCalculation>()
    private val pasteModels = mutableMapOf<UUID, BuilderPastePreviewModel>()
    private val fixedPasteOrigins = mutableMapOf<UUID, BuilderBlockPos>()
    private var bookSites = mutableMapOf<UUID, ConstructionSite>()
    private var bookBossBars = mutableMapOf<UUID, BossBar>()
    private var viewerRefresh: ScheduledTask? = null
    private val movementTask: ScheduledTask
    private val guidanceTask: ScheduledTask
    private val blockTransform = BuilderDisplayGeometry.blockTransform(blockDisplayScale)
    private val planningWork = planningTasks ?: BuilderPlanningWork(taskScope)
    private val ownsPlanningWork = planningTasks == null
    private var closed = false
    private val terminal = CompletableFuture<Void>()

    init {
        require(maxPlanDisplays in 32..4096)
        require(planDisplayRange.isFinite() && planDisplayRange in 8.0..128.0)
        require(guidancePeriodTicks in 5L..100L)
        require(movementPeriodTicks in 1L..20L)
        movementTask = checkNotNull(
            taskScope.runTimer(0L, movementPeriodTicks) {
                movingPreviews.values.toList().forEach(MovingPreview::update)
                refreshBookEyes()
            },
        ) { "Builder preview movement task scope is inactive" }
        guidanceTask = checkNotNull(
            taskScope.runTimer(0L, guidancePeriodTicks) {
                bookSites.values.toList().forEach { site ->
                    if (site.player.isOnline) {
                        movingPreviews[site.player.uniqueId to Layer.BOOK]?.refreshSurface()
                        showBookActionBar(site)
                    }
                }
            },
        ) { "Builder preview guidance task scope is inactive" }
        plugin.server.pluginManager.registerEvents(this, plugin)
    }

    /** Main-thread presentation owner; the window worker sees only copied coordinates. */
    private inner class MovingPreview(
        val player: Player,
        val worldId: UUID,
        val layer: Layer,
        val sourceId: UUID?,
        points: BuilderPreviewPointSnapshot,
        private val decorations: (BuilderBlockPos?) -> List<DisplaySpec>,
        private var origin: BuilderBlockPos? = null,
        private val onRendered: (BuilderBlockPos?) -> Unit = {},
        private val createSpec: (Int, BuilderBlockPos?) -> DisplaySpec?,
    ) : AutoCloseable {
        private var selected: List<Int>? = null
        private var specs = emptyMap<Int, DisplaySpec?>()
        private var specOrigin: BuilderBlockPos? = null
        private var suspended = false
        private var failed = false
        private var rendered = false
        private var previewClosed = false
        private var renderGeneration = 0L
        private var rendering = false
        private var pendingRefresh: Boolean? = null
        private val window = BuilderAsyncPreviewWindow(
            taskScope,
            points,
            maxPlanDisplays,
            onChange = { indices ->
                if (isVisible()) {
                    selected = indices
                    render(refresh = false)
                } else suspend()
            },
            onFailure = ::renderFailed,
        )

        private fun isVisible() = !closed && !previewClosed && player.isOnline && player.world.uid == worldId

        fun awaitingPlacement() = !rendered || failed || suspended || !isVisible()

        fun update() {
            if (!isVisible()) {
                suspend()
                return
            }
            suspended = false
            val eye = player.eyeLocation
            window.update(BuilderPreviewPoint(eye.x - (origin?.x ?: 0), eye.y - (origin?.y ?: 0), eye.z - (origin?.z ?: 0)))
        }

        fun move(anchor: BuilderBlockPos) {
            if (origin == anchor) return
            origin = anchor
            update()
            if (!suspended) render(refresh = true)
        }

        fun refreshSurface() {
            update()
            if (!suspended) render(refresh = true)
        }

        fun suspend() {
            if (!suspended) {
                suspended = true
                window.invalidate()
                invalidateRender()
                selected = null
                specs = emptyMap()
                rendered = false
                remove(player.uniqueId, layer)
            }
        }

        private fun render(refresh: Boolean) {
            val indices = selected ?: return
            if (rendering) {
                pendingRefresh = pendingRefresh == true || refresh
                return
            }
            rendering = true
            val generation = renderGeneration
            fun current() = generation == renderGeneration && !suspended && isVisible()
            val key = player.uniqueId to layer
            val previous = scenes[key]?.takeIf { it.worldId == worldId }
            if (previous == null) remove(player.uniqueId, layer)
            val previousSpecs = specs
            val renderOrigin = origin
            val nextSpecs = LinkedHashMap<Int, DisplaySpec?>()
            val byKey = LinkedHashMap<DisplayKey, DisplaySpec>()
            val keys = ArrayList<DisplayKey>()
            val cubes = mutableMapOf<BuilderBlockPos, DisplayKey>()
            fun retain(spec: DisplaySpec?, part: Int) {
                if (spec != null) {
                    val keyed = if (layer == Layer.PASTE) spec.copy(part = part) else spec
                    byKey[keyed.key] = keyed
                    keys += keyed.key
                    keyed.opaqueCell?.let { cubes[it] = keyed.key }
                }
            }
            var cursor = 0
            planningWork.capture(::current) {
                if (cursor < indices.size) {
                    val index = indices[cursor++]
                    val spec = if (!refresh && specOrigin == renderOrigin && previousSpecs.containsKey(index)) previousSpecs[index]
                        else createSpec(index, renderOrigin)
                    nextSpecs[index] = spec
                    retain(spec, index)
                    false
                } else {
                    decorations(renderOrigin).forEachIndexed { index, spec -> retain(spec, -1 - index) }
                    true
                }
            }.thenCompose {
                // Only immutable keys and detached packet records cross to the worker.
                val previousEntities = previous?.entities.orEmpty()
                planningWork.compute {
                    // Match exposed faces to other exposed faces first. An unchanged position which
                    // just became internal must not strand the ID the viewer could reuse on the new face.
                    val occlusion = BuilderBookOcclusion.create(cubes)
                    val oldInterior = previous?.occlusion?.interiorKeys.orEmpty()
                    val newInterior = occlusion?.interiorKeys.orEmpty()
                    val delta = BuilderDisplaySceneDiff.between(
                        if (oldInterior.isEmpty()) previousEntities.keys else previousEntities.keys - oldInterior,
                        if (newInterior.isEmpty()) keys else keys.filterNot(newInterior::contains),
                    )
                    val entities = LinkedHashMap<DisplayKey, BuilderPacketDisplay>(delta.retained.size + delta.added.size)
                    delta.retained.filterNot { it is DisplayKey.Part }.forEach { entities[it] = previousEntities.getValue(it) }
                    val reuse = if (layer == Layer.BOOK) reuseBookDisplays(delta, previousEntities, entities)
                        else previousEntities
                    val pending = delta.added.filterNotTo(ArrayList(), entities::containsKey)
                    delta.retained.filterTo(pending) { it is DisplayKey.Part }
                    // Keep a reserve for a viewer whose eye enters the model or whose neighbour
                    // chunk is missing. These records are never sent to an outside viewer.
                    for (hidden in newInterior) {
                        if (hidden in oldInterior) entities[hidden] = previousEntities.getValue(hidden)
                        else pending += hidden
                    }
                    PreparedScene(pending, entities, reuse, occlusion)
                }
            }.thenCompose { (added, entities, reuse, occlusion) ->
                planningWork.onMain {
                    var addedIndex = 0
                    planningWork.capture(::current) {
                        if (addedIndex < added.size) {
                            val displayKey = added[addedIndex++]
                            entities[displayKey] = packetDisplay(player.world, byKey.getValue(displayKey), reuse[displayKey],
                                bookPreview = layer == Layer.BOOK)
                            false
                        } else {
                            // Keep the old scene throughout preparation, then publish one complete delta.
                            if (entities.isEmpty()) remove(player.uniqueId, layer)
                            else {
                                val scene = Scene(worldId, entities, occlusion)
                                scenes[key] = scene
                                syncScene(key)
                            }
                            specs = nextSpecs
                            specOrigin = renderOrigin
                            onRendered(renderOrigin)
                            true
                        }
                    }
                }.thenCompose { it }
            }.whenComplete { _, failure ->
                planningWork.onMain {
                    if (generation == renderGeneration && !previewClosed && !closed) {
                        rendering = false
                        if (!isVisible()) suspend()
                        else {
                            if (failure == null) {
                                rendered = true
                                failed = false
                            } else {
                                var cause: Throwable = failure
                                while (cause is CompletionException && cause.cause != null) cause = requireNotNull(cause.cause)
                                if (cause !is CancellationException) {
                                    window.invalidate()
                                    renderFailed(cause)
                                }
                            }
                            val refreshAgain = pendingRefresh
                            pendingRefresh = null
                            if (refreshAgain != null) render(refreshAgain)
                        }
                    }
                }
            }
        }

        private fun renderFailed(failure: Throwable) {
            if (!rendered) remove(player.uniqueId, layer)
            if (!failed) {
                failed = true
                plugin.logger.warning("Builder preview window failed for ${player.uniqueId}: ${failure.message}")
            }
        }

        private fun invalidateRender() {
            renderGeneration++
            rendering = false
            pendingRefresh = null
        }

        override fun close() {
            previewClosed = true
            invalidateRender()
            window.close()
        }
    }

    /**
     * The exact intersection is already retained. Match the rest once per scene, off-thread.
     * Prefer a metadata-only change at the same position, then a single absolute move with
     * identical appearance. Keep each ID in one client chunk even if a move is deferred and
     * the old chunk is evicted before Netty has caught up with the desired scene.
     */
    private fun reuseBookDisplays(
        delta: BuilderDisplaySceneDelta<DisplayKey>,
        previous: Map<DisplayKey, BuilderPacketDisplay>,
        entities: MutableMap<DisplayKey, BuilderPacketDisplay>,
    ): Map<DisplayKey, BuilderPacketDisplay> {
        if (delta.removed.isEmpty() || delta.added.isEmpty()) return emptyMap()
        fun DisplayKey.Geometry.pose() = copy(blockState = "")
        fun DisplayKey.Geometry.appearanceInChunk() = copy(x = floor(x / 16), y = 0.0, z = floor(z / 16))

        val available = delta.removed.filterIsInstance<DisplayKey.Geometry>().associateByTo(linkedMapOf()) { it.pose() }
        val replacements = mutableMapOf<DisplayKey, BuilderPacketDisplay>()
        val additions = delta.added.filterIsInstance<DisplayKey.Geometry>()
        for (next in additions) {
            val old = available.remove(next.pose()) ?: continue
            replacements[next] = previous.getValue(old)
        }
        val movable = mutableMapOf<DisplayKey.Geometry, ArrayDeque<BuilderPacketDisplay>>()
        for (old in available.values) {
            movable.getOrPut(old.appearanceInChunk()) { ArrayDeque() }.addLast(previous.getValue(old))
        }
        for (next in additions) {
            if (next in replacements) continue
            val old = movable[next.appearanceInChunk()]?.removeFirstOrNull() ?: continue
            entities[next] = old.copy(x = next.x, y = next.y, z = next.z)
        }
        return replacements
    }

    override fun selection(player: Player, points: BuilderSelectionPoints, selection: BuilderSelection?) {
        val specs = buildList {
            selection?.let { addAll(bounds(it, Material.CYAN_STAINED_GLASS, Color.AQUA)) }
            points.first?.takeIf { it.worldId == player.world.uid }?.let {
                add(marker(it, Material.LIGHT_BLUE_STAINED_GLASS, Color.fromRGB(72, 170, 255)))
            }
            points.second?.takeIf { it.worldId == player.world.uid }?.let {
                add(marker(it, Material.LIME_STAINED_GLASS, Color.LIME))
            }
        }
        replace(player, Layer.SELECTION, specs)
    }

    override fun selectionTarget(player: Player, position: BuilderBlockPos?) {
        if (closed) return
        if (position == null || position.worldId != player.world.uid) {
            clearSelectionTarget(player.uniqueId)
            return
        }
        replace(player, Layer.TARGET, bounds(listOf(position), Material.WHITE_STAINED_GLASS, Color.WHITE))
    }

    override fun clearSelectionTarget(playerId: UUID) = remove(playerId, Layer.TARGET)

    override fun placementAssist(player: Player, position: BuilderBlockPos, blocked: Boolean) {
        if (closed) return
        if (position.worldId != player.world.uid) {
            clearPlacementAssist(player.uniqueId)
            return
        }
        val appearance = BuilderPlacementAssistAppearance.forState(blocked)
        replace(player, Layer.ASSIST, edgeSpecs(
            BuilderPlacementAssistAppearance.edges(position), appearance.material, Color.fromRGB(appearance.glowRgb),
        ))
        assistTargets[player.uniqueId] = position to blocked
    }

    override fun placementAssistReady(player: Player, position: BuilderBlockPos, blocked: Boolean): Boolean {
        if (closed || !player.isOnline || position.worldId != player.world.uid ||
            player.uniqueId in layerTargets ||
            assistTargets[player.uniqueId] != (position to blocked) || scenes[player.uniqueId to Layer.ASSIST] == null) return false
        val connection = packets.targetConnection(player) ?: return false
        return connection.isAdmitted(targetDisplays(player))
    }

    override fun clearPlacementAssist(playerId: UUID) = remove(playerId, Layer.ASSIST)

    override fun layerPreview(player: Player, positions: List<BuilderBlockPos>, material: BlockData, face: BlockFace): Boolean {
        if (closed) return false
        val id = player.uniqueId
        val world = player.world.uid
        if (!player.isOnline || positions.size !in 1..BuilderLayerShape.LIMIT || face !in BuilderPlacementAssistGeometry.cardinalFaces ||
            positions.any { it.worldId != world }) {
            clearLayerPreview(id)
            return false
        }
        val target = BuilderLayerPreview(positions, face, material.asString)
        if (layerTargets[id] != target) {
            val geometry = target.geometry()
            val gold = Color.fromRGB(0xFFE077)
            val aqua = Color.fromRGB(0x62E7E1)
            val specs = buildList {
                addAll(edgeSpecs(geometry.anchor, BuilderLayerPreview.ANCHOR, gold))
                addAll(edgeSpecs(geometry.grid, BuilderLayerPreview.GRID, aqua))
                for (sample in geometry.samples) {
                    add(DisplaySpec(sample.x, sample.y, sample.z, material, sample.scaleX, sample.scaleY, sample.scaleZ,
                        glow = aqua, blockState = target.blockState))
                }
            }
            if (specs.size > MAX_COMPACT_PREVIEW_DISPLAYS) {
                clearLayerPreview(id)
                return false
            }
            replace(player, Layer.WAND, specs)
            layerTargets[id] = target
        }
        val scene = scenes[id to Layer.WAND] ?: return false
        return packets.targetConnection(player)?.isAdmitted(scene.entities.values.toList()) == true
    }

    override fun clearLayerPreview(playerId: UUID) = remove(playerId, Layer.WAND)

    override fun suppressSelectionGlow(playerId: UUID, suppressed: Boolean) {
        if (closed) return
        val changed = if (suppressed) suppressedSelectionGlow.add(playerId) else suppressedSelectionGlow.remove(playerId)
        if (!changed) return
        val key = playerId to Layer.SELECTION
        if (key in scenes) syncScene(key)
    }

    override fun clearSelection(playerId: UUID) {
        remove(playerId, Layer.SELECTION)
    }

    override fun paste(
        player: Player,
        model: BuilderPastePreviewModel,
        anchor: BuilderBlockPos,
        displayed: (BuilderBlockPos) -> Unit,
    ) {
        if (closed || player.world.uid != anchor.worldId) return
        val key = player.uniqueId to Layer.PASTE
        if (pasteModels[player.uniqueId] === model) {
            movingPreviews[key]?.let { it.move(anchor); return }
        }
        movingPreviews.remove(key)?.close()
        pasteModels[player.uniqueId] = model
        val rotatedData = mutableMapOf<String, BlockData>()
        movingPreviews[key] = MovingPreview(
            player, anchor.worldId, Layer.PASTE, null, model.points,
            decorations = { current ->
                val offset = checkNotNull(current)
                edgeSpecs(model.bounds.map { edge -> edge.copy(x = edge.x + offset.x, y = edge.y + offset.y,
                    z = edge.z + offset.z) }, Material.ORANGE_STAINED_GLASS, Color.fromRGB(255, 177, 66)) +
                    edgeSpecs(BuilderDisplayGeometry.originMarker(offset), Material.LIME_CONCRETE, Color.LIME)
            },
            origin = anchor,
            onRendered = { displayed(checkNotNull(it)) },
        ) { index, current ->
            val offset = checkNotNull(current)
            val copied = model.blocks[index]
            val x = Math.addExact(offset.x, copied.dx)
            val y = Math.addExact(offset.y, copied.dy)
            val z = Math.addExact(offset.z, copied.dz)
            val world = player.world
            if (y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(x shr 4, z shr 4) ||
                !world.worldBorder.isInside(Location(world, x + .5, y + .5, z + .5))
            ) null else {
                val data = rotatedData.getOrPut(copied.blockData) {
                    blockDataRotation.rotate(Bukkit.createBlockData(copied.blockData), model.rotation)
                }
                previewTransform(world, x, y, z, data)?.let { transform ->
                    DisplaySpec(x + transform.offset.toDouble(), y + transform.offset.toDouble(), z + transform.offset.toDouble(),
                        data, transform.scale, transform.scale, transform.scale, glow = Color.fromRGB(255, 177, 66))
                }
            }
        }.also(MovingPreview::update)
    }

    override fun freezePaste(playerId: UUID) {
        movingPreviews.remove(playerId to Layer.PASTE)?.close()
    }

    override fun fixedPaste(player: Player, anchor: BuilderBlockPos) {
        freezePaste(player.uniqueId)
        fixedPasteOrigins[player.uniqueId] = anchor
    }

    override fun clearPaste(playerId: UUID) {
        pasteModels.remove(playerId)
        fixedPasteOrigins.remove(playerId)
        movingPreviews.remove(playerId to Layer.PASTE)?.close()
        remove(playerId, Layer.PASTE)
        remove(playerId, Layer.PASTE_ORIGIN)
    }

    override fun plan(player: Player, plan: BuilderPlan) {
        if (closed) return
        if (plan.changes.firstOrNull()?.position?.worldId != player.world.uid) {
            clearPlan(player.uniqueId)
            return
        }
        val key = player.uniqueId to Layer.PLAN
        movingPreviews[key]?.takeIf { it.sourceId == plan.id }?.let {
            it.refreshSurface()
            return
        }
        if (pendingPlans[player.uniqueId]?.plan === plan) return
        val request = PlanCalculation(plan)
        val playerId = player.uniqueId
        val worldId = player.world.uid
        pendingPlans[playerId] = request
        movingPreviews.remove(key)?.close()
        try {
            val token = taskScope.token()
            checkNotNull(taskScope.runAsync(token) {
                val model = runCatching { BuilderPlanPreviewGeometry.create(plan.changes) }
                taskScope.runSync(token) {
                    if (!closed && pendingPlans[playerId] === request) {
                        pendingPlans.remove(playerId)
                        if (player.isOnline && player.world.uid == worldId) {
                            model.fold(
                                onSuccess = { geometry ->
                                    runCatching { installPlan(player, plan, geometry) }.onFailure { planFailed(playerId, it) }
                                },
                                onFailure = { planFailed(playerId, it) },
                            )
                        }
                    }
                }
            }) { "Builder preview geometry task was not scheduled" }
        } catch (failure: Throwable) {
            if (pendingPlans.remove(playerId, request)) planFailed(playerId, failure)
        }
    }

    private fun planFailed(playerId: UUID, failure: Throwable) {
        remove(playerId, Layer.PLAN)
        plugin.logger.warning("Builder preview geometry failed for $playerId: ${failure.message}")
    }

    private fun installPlan(player: Player, plan: BuilderPlan, geometry: BuilderPlanPreviewGeometry) {
        val key = player.uniqueId to Layer.PLAN
        val blockStates = mutableMapOf<String, String>()
        movingPreviews[key] = MovingPreview(
            player, player.world.uid, Layer.PLAN, plan.id, geometry.points,
            { edgeSpecs(geometry.bounds, Material.MAGENTA_STAINED_GLASS, Color.fromRGB(197, 116, 255)) },
            onRendered = {
                if (plan.kind == BuilderPlanKind.PASTE) fixedPasteOrigins[player.uniqueId]?.let { anchor ->
                    clearPaste(player.uniqueId)
                    replace(player, Layer.PASTE_ORIGIN,
                        edgeSpecs(BuilderDisplayGeometry.originMarker(anchor), Material.LIME_CONCRETE, Color.LIME))
                }
            },
        ) { index, _ ->
            val change = plan.changes[index]
            val after = Bukkit.createBlockData(change.afterBlockData)
            val removal = after.material.isAir
            val position = change.position
            previewTransform(player.world, position.x, position.y, position.z, after, removal)?.let { transform ->
                DisplaySpec(
                    x = position.x + transform.offset.toDouble(),
                    y = position.y + transform.offset.toDouble(),
                    z = position.z + transform.offset.toDouble(),
                    blockData = if (removal) Material.RED_STAINED_GLASS.createBlockData() else after,
                    scaleX = transform.scale,
                    scaleY = transform.scale,
                    scaleZ = transform.scale,
                    glow = if (removal) Color.RED else Color.fromRGB(197, 116, 255),
                    blockState = if (removal) "minecraft:red_stained_glass"
                        else blockStates.getOrPut(change.afterBlockData) { after.asString },
                )
            }
        }.also(MovingPreview::update)
    }

    override fun clearPlan(playerId: UUID) {
        pendingPlans.remove(playerId)
        movingPreviews.remove(playerId to Layer.PLAN)?.close()
        remove(playerId, Layer.PLAN)
    }

    override fun open(site: ConstructionSite) {
        if (closed) return
        openBookWindow(site)
        showBookGuidance(site, showTitle = true)
    }

    override fun refresh(site: ConstructionSite) {
        if (closed) return
        openBookWindow(site)
        showBookGuidance(site, showTitle = false)
    }

    override fun bookPlacementPending(site: ConstructionSite): Boolean {
        val id = site.player.uniqueId
        if (site.transforming || bookSites[id] !== site) return true
        val key = id to Layer.BOOK
        if (movingPreviews[key]?.awaitingPlacement() != false) return true
        val own = scenes[key]?.entities?.values ?: return true
        return audiences[id]?.settled(id, own) != true
    }

    override fun close(playerId: UUID) {
        remove(playerId, Layer.BOOK)
        closeBookGuidance(playerId)
    }

    private fun showBookGuidance(site: ConstructionSite, showTitle: Boolean) {
        val player = site.player
        val locale = BuilderLocalePolicy.localeTag(player)
        bookSites[player.uniqueId] = site
        val name = messages.literal(BuildBookItems.compactTitle(site.bookData.title, 16))
        val bossBar = bookBossBars[player.uniqueId] ?: BossBar.bossBar(
            messages.render(
                if (site.bookData.draft) "book.preview.bossbar-draft" else "book.preview.bossbar-active",
                locale,
                mapOf("name" to name),
            ),
            1f,
            if (site.bookData.draft) BossBar.Color.YELLOW else BossBar.Color.GREEN,
            BossBar.Overlay.PROGRESS,
        ).also {
            bookBossBars[player.uniqueId] = it
            player.showBossBar(it)
        }
        bossBar.name(
            messages.render(
                if (site.bookData.draft) "book.preview.bossbar-draft" else "book.preview.bossbar-active",
                locale,
                mapOf("name" to name),
            ),
        )
        bossBar.color(if (site.bookData.draft) BossBar.Color.YELLOW else BossBar.Color.GREEN)
        showBookActionBar(site)
        if (showTitle) {
            player.showTitle(
                Title.title(
                    messages.render("book.preview.title", locale),
                    messages.render("book.preview.subtitle", locale),
                    5,
                    35,
                    10,
                ),
            )
        }
    }

    private fun showBookActionBar(site: ConstructionSite) {
        if (worldBookControlsEnabled) return // The world controls own their hint, including the close-range menu fallback.
        site.player.sendActionBar(messages.render("book.preview.actionbar", BuilderLocalePolicy.localeTag(site.player)))
    }

    private fun closeBookGuidance(playerId: UUID) {
        val player = bookSites.remove(playerId)?.player ?: Bukkit.getPlayer(playerId)
        movingPreviews.remove(playerId to Layer.BOOK)?.close()
        bookBossBars.remove(playerId)?.let { bar -> player?.hideBossBar(bar) }
        player?.sendActionBar(Component.empty())
    }

    private fun openBookWindow(site: ConstructionSite) {
        val key = site.player.uniqueId to Layer.BOOK
        movingPreviews.remove(key)?.close()
        if (site.player.world.uid != site.world.uid) {
            remove(site.player.uniqueId, Layer.BOOK)
            return
        }
        val model = bookModel(site)
        val decorations = buildList {
            model.bounds.takeIf(List<*>::isNotEmpty)?.let {
                addAll(bounds(it, Material.ORANGE_STAINED_GLASS, Color.fromRGB(255, 177, 66)))
            }
            val anchor = site.centerBlock
            val origin = BuilderDisplayGeometry.originMarker(
                BuilderBlockPos(site.world.uid, anchor.blockX, anchor.blockY, anchor.blockZ),
            )
            origin.forEach { edge ->
                add(
                    DisplaySpec(
                        edge.x,
                        edge.y,
                        edge.z,
                        Material.LIME_CONCRETE.createBlockData(),
                        edge.scaleX,
                        edge.scaleY,
                        edge.scaleZ,
                        glow = Color.LIME,
                    ),
                )
            }
        }
        movingPreviews[key] = MovingPreview(
            site.player, site.world.uid, Layer.BOOK, null,
            BuilderPreviewPointSnapshot.copyOf(model.bounds.map { BuilderPreviewPoint(it.x + .5, it.y + .5, it.z + .5) }),
            { decorations },
        ) { index, _ ->
            val block = model.blocks[index]
            val position = model.bounds[index]
            previewTransform(site.world, position.x, position.y, position.z, block.blockData)?.let { transform ->
                DisplaySpec(
                    position.x + transform.offset.toDouble(),
                    position.y + transform.offset.toDouble(),
                    position.z + transform.offset.toDouble(),
                    block.blockData,
                    transform.scale,
                    transform.scale,
                    transform.scale,
                    glow = Color.fromRGB(255, 177, 66),
                    blockState = block.blockState,
                    // Intentionally spaced cubes and enlarged replacements are never taken as cover.
                    opaqueCell = position.takeIf { block.opaque && blockTransform.scale == 1f && transform.scale <= 1f },
                )
            }
        }.also(MovingPreview::update)
    }

    private fun previewTransform(
        world: org.bukkit.World,
        x: Int,
        y: Int,
        z: Int,
        preview: BlockData,
        removal: Boolean = false,
    ): BuilderDisplayBlockTransform? {
        if (!antiZFighting) return blockTransform
        if (y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(x shr 4, z shr 4)) return null
        val existing = world.getBlockAt(x, y, z).blockData
        return BuilderPreviewSurface.transform(
            blockTransform,
            matchesWorld = !removal && existing == preview,
            occupied = !existing.material.isAir,
        )
    }

    private fun bookModel(site: ConstructionSite): BookModel {
        val palette = mutableMapOf<String, BookBlock?>()
        val blocks = ArrayList<BookBlock>()
        val bounds = ArrayList<BuilderBlockPos>()
        val worldId = site.world.uid
        for (relative in site.relativePositionsBottomUp()) {
            val state = site.sourceBlock(relative)
            if (state !in palette) {
                palette[state] = try {
                    Bukkit.createBlockData(state).takeUnless { it.material.isAir }?.let(::BookBlock)
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            val block = palette[state] ?: continue
            val location = site.worldLocation(relative)
            blocks += block
            bounds += BuilderBlockPos(worldId, location.blockX, location.blockY, location.blockZ)
        }
        return BookModel(blocks, bounds)
    }

    private fun bounds(selection: BuilderSelection, material: Material, glow: Color): List<DisplaySpec> = bounds(
        listOf(selection.first, selection.second), material, glow,
    )

    private fun bounds(positions: List<BuilderBlockPos>, material: Material, glow: Color): List<DisplaySpec> {
        return edgeSpecs(BuilderDisplayGeometry.bounds(positions), material, glow)
    }

    private fun edgeSpecs(edges: List<BuilderDisplayEdge>, material: Material, glow: Color): List<DisplaySpec> {
        val data = material.createBlockData()
        return edges.map { edge ->
            DisplaySpec(
                edge.x,
                edge.y,
                edge.z,
                data,
                edge.scaleX,
                edge.scaleY,
                edge.scaleZ,
                glow = glow,
            )
        }
    }

    private fun marker(position: BuilderBlockPos, material: Material, glow: Color) = DisplaySpec(
        position.x + .375,
        position.y + .375,
        position.z + .375,
        material.createBlockData(),
        .25f,
        .25f,
        .25f,
        glow = glow,
    )

    private fun replace(player: Player, layer: Layer, specs: List<DisplaySpec>) {
        val key = player.uniqueId to layer
        val previous = scenes[key]?.takeIf { it.worldId == player.world.uid }
        if (previous == null) remove(player.uniqueId, layer)
        if (specs.isEmpty() || !player.isOnline) {
            remove(player.uniqueId, layer)
            return
        }
        val previousEntities = previous?.entities.orEmpty()
        val keyedSpecs = if (layer.compact)
            specs.mapIndexed { index, spec -> spec.copy(part = index) } else specs
        val nextSpecs = keyedSpecs.associateBy(DisplaySpec::key)
        val delta = BuilderDisplaySceneDiff.between(previousEntities.keys, nextSpecs.keys.toList())
        val nextEntities = LinkedHashMap<DisplayKey, BuilderPacketDisplay>(delta.retained.size + delta.added.size)
        delta.retained.forEach { displayKey ->
            val previousDisplay = previousEntities.getValue(displayKey)
            nextEntities[displayKey] = if (displayKey is DisplayKey.Part)
                packetDisplay(player.world, nextSpecs.getValue(displayKey), previousDisplay) else previousDisplay
        }
        delta.added.forEach { displayKey ->
            val spec = nextSpecs.getValue(displayKey)
            nextEntities[displayKey] = packetDisplay(player.world, spec)
        }
        val scene = Scene(player.world.uid, nextEntities)
        // Publish before enqueueing so cleanup can remove even a partially sent scene.
        scenes[key] = scene
        syncScene(key)
    }

    private fun packetDisplay(world: World, spec: DisplaySpec, previous: BuilderPacketDisplay? = null,
        bookPreview: Boolean = false) = BuilderPacketDisplay(
        entityId = previous?.entityId ?: packets.nextEntityId(world), uuid = previous?.uuid ?: UUID.randomUUID(),
        x = spec.x, y = spec.y, z = spec.z,
        blockStateId = packets.blockStateId(spec.blockData),
        scaleX = spec.scaleX, scaleY = spec.scaleY, scaleZ = spec.scaleZ,
        translateX = spec.translateX, translateY = spec.translateY, translateZ = spec.translateZ,
        glowRgb = spec.glow.asRGB(), viewRange = (planDisplayRange / 64.0).toFloat(),
        bookPreview = bookPreview,
    )

    override fun syncBookViewer(viewer: Player) {
        if (viewer.isOnline) refreshViewersNextTick()
    }

    private fun syncScene(key: Pair<UUID, Layer>) {
        if (closed) return
        if (key.second.compact) {
            val player = Bukkit.getPlayer(key.first)
            if (player == null) targetAudiences.remove(key.first)?.close() else syncTarget(player)
            return
        }
        val candidates = if (key.second == Layer.BOOK) Bukkit.getOnlinePlayers()
            else listOfNotNull(Bukkit.getPlayer(key.first))
        candidates.forEach(::syncViewer)
    }

    private fun syncTarget(viewer: Player) {
        val id = viewer.uniqueId
        val displays = targetDisplays(viewer)
        val connection = if (displays.isNotEmpty()) packets.targetConnection(viewer) else null
        if (connection == null) {
            targetAudiences.remove(id)?.close()
            return
        }
        targetAudiences.getOrPut(id, ::BuilderPacketScene)
            .update(displays, mapOf(id to BuilderPacketViewer(connection, chunkVisibility(viewer))))
    }

    private fun targetDisplays(viewer: Player): List<BuilderPacketDisplay> {
        if (!viewer.isOnline) return emptyList()
        fun visible(layer: Layer) = scenes[viewer.uniqueId to layer]?.takeIf { viewer.world.uid == it.worldId }
        // The held wand owns the compact frame. Never mix a second tool's cursor into it.
        return visible(Layer.WAND)?.entities?.values?.toList()
            ?: listOf(Layer.TARGET, Layer.ASSIST).flatMap { visible(it)?.entities?.values.orEmpty() }
    }

    private fun syncViewer(viewer: Player) {
        val viewerId = viewer.uniqueId
        bookEyes.remove(viewerId)
        if (!viewer.isOnline) {
            audiences.remove(viewerId)?.close()
            return
        }
        val sent = chunkVisibility(viewer)
        val displays = buildList {
            scenes.forEach { (key, scene) ->
                if (!key.second.compact && viewer.world.uid == scene.worldId && (viewerId == key.first ||
                    key.second == Layer.BOOK && viewer.hasPermission(BUILDER_PREVIEW_ADMIN_PERMISSION))) {
                    if (key.second == Layer.SELECTION && key.first in suppressedSelectionGlow) {
                        addAll(scene.entities.values.map { it.copy(glowing = false) })
                    } else if (scene.occlusion != null) {
                        val eye = bookEyes.getOrPut(viewerId) { eyeBlock(viewer) }
                        for ((displayKey, display) in scene.entities) {
                            if (!scene.occlusion.hidden(displayKey, eye, sent)) add(display)
                        }
                    } else addAll(scene.entities.values)
                }
            }
        }
        val connection = if (displays.isNotEmpty()) packets.connection(viewer) else null
        if (connection == null) {
            audiences.remove(viewerId)?.close()
            return
        }
        audiences.getOrPut(viewerId, ::BuilderPacketScene)
            .update(displays, mapOf(viewerId to BuilderPacketViewer(connection, sent)))
    }

    private fun eyeBlock(viewer: Player) = viewer.eyeLocation.let {
        BuilderBlockPos(viewer.world.uid, it.blockX, it.blockY, it.blockZ)
    }

    /** A camera can enter a solid preview without changing the nearest-K selection. */
    private fun refreshBookEyes() {
        if (bookEyes.isEmpty()) return
        for ((id, previous) in bookEyes.toMap()) {
            val viewer = Bukkit.getPlayer(id) ?: continue
            val next = eyeBlock(viewer)
            if (previous == next) continue
            bookEyes[id] = next
            if (scenes.values.any { scene ->
                    val mask = scene.occlusion
                    mask != null && (mask.nearCamera(previous) || mask.nearCamera(next))
                }) syncViewer(viewer)
        }
    }

    @EventHandler
    fun onTick(@Suppress("UNUSED_PARAMETER") event: ServerTickStartEvent) = packets.onServerTick()

    @EventHandler
    fun onChunkLoad(event: PlayerChunkLoadEvent) = refreshViewersNextTick()

    @EventHandler
    fun onChunkUnload(event: PlayerChunkUnloadEvent) {
        audiences[event.player.uniqueId]?.forgetChunk(event.player.uniqueId, event.chunk.chunkKey)
        targetAudiences[event.player.uniqueId]?.forgetChunk(event.player.uniqueId, event.chunk.chunkKey)
        if (event.player.uniqueId in bookEyes) refreshViewersNextTick()
    }

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) = refreshViewersNextTick()

    @EventHandler
    fun onWorldChange(event: PlayerChangedWorldEvent) = resetViewer(event.player.uniqueId)

    @EventHandler
    fun onRespawn(event: PlayerPostRespawnEvent) = resetViewer(event.player.uniqueId)

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        bookEyes.remove(event.player.uniqueId)
        pendingPlans.remove(event.player.uniqueId)
        audiences.remove(event.player.uniqueId)?.close()
        targetAudiences.remove(event.player.uniqueId)?.close()
        packets.forget(event.player)
    }

    private fun resetViewer(playerId: UUID) {
        bookEyes.remove(playerId)
        pendingPlans.remove(playerId)
        audiences.remove(playerId)?.close()
        targetAudiences.remove(playerId)?.close()
        movingPreviews.filterKeys { it.first == playerId }.values.forEach(MovingPreview::suspend)
        refreshViewersNextTick()
    }

    private fun refreshViewersNextTick() {
        if (closed || viewerRefresh != null || scenes.isEmpty()) return
        viewerRefresh = taskScope.runLater(1L) {
            viewerRefresh = null
            if (!closed) Bukkit.getOnlinePlayers().forEach { viewer -> syncViewer(viewer); syncTarget(viewer) }
        }
    }

    private fun remove(playerId: UUID, layer: Layer) {
        if (layer == Layer.ASSIST) assistTargets.remove(playerId)
        if (layer == Layer.WAND) layerTargets.remove(playerId)
        val key = playerId to layer
        if (scenes.remove(key) != null) syncScene(key)
    }

    override fun clearPlayer(playerId: UUID) {
        pendingPlans.remove(playerId)
        pasteModels.remove(playerId)
        fixedPasteOrigins.remove(playerId)
        suppressedSelectionGlow.remove(playerId)
        movingPreviews.keys.filter { it.first == playerId }.forEach { movingPreviews.remove(it)?.close() }
        Layer.entries.forEach { remove(playerId, it) }
        closeBookGuidance(playerId)
    }

    override fun close() { closeAsync() }

    override fun closeAsync(): CompletableFuture<Void> {
        if (closed) return terminal.copy()
        closed = true
        HandlerList.unregisterAll(this)
        movementTask.cancel()
        guidanceTask.cancel()
        viewerRefresh?.cancel()
        viewerRefresh = null
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        // Lifecycle cleanup is deliberately immediate; gameplay window updates remain budgeted.
        bookBossBars.forEach { (id, bar) -> attempt {
            val player = bookSites[id]?.player ?: plugin.server.getPlayer(id)
            player?.hideBossBar(bar)
            player?.sendActionBar(Component.empty())
        } }
        movingPreviews.values.forEach { attempt(it::close) }
        if (ownsPlanningWork) attempt { (planningWork as AutoCloseable).close() }
        audiences.values.forEach { audience -> attempt { audience.close() } }
        audiences.clear()
        bookEyes.clear()
        targetAudiences.values.forEach { audience -> attempt { audience.close() } }
        targetAudiences.clear()
        bookBossBars.clear()
        bookSites.clear()
        scenes.clear()
        assistTargets.clear()
        layerTargets.clear()
        movingPreviews.clear()
        pendingPlans.clear()
        pasteModels.clear()
        fixedPasteOrigins.clear()
        suppressedSelectionGlow.clear()
        val nativeFailure = failure
        val packetDrain = runCatching { packets.closeAsync() }.getOrElse { CompletableFuture.failedFuture(it) }
        packetDrain.whenComplete { _, packetFailure ->
            val primary = nativeFailure ?: packetFailure
            if (primary == null) terminal.complete(null) else {
                if (nativeFailure != null && packetFailure != null && nativeFailure !== packetFailure) nativeFailure.addSuppressed(packetFailure)
                terminal.completeExceptionally(primary)
            }
        }
        return terminal.copy()
    }
}
