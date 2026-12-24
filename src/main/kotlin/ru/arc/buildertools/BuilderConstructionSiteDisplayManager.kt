package ru.arc.buildertools

import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.autobuild.BuildBookItems
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.scene.PacketDisplayScene
import ru.arc.paper.scene.PaperSpatialControls
import ru.arc.paper.scene.PaperSpatialSpace
import ru.arc.paper.scene.SceneAudience
import ru.arc.paper.scene.SceneDisplayStyle
import ru.arc.paper.scene.SceneFrame
import ru.arc.paper.scene.ScenePart
import ru.arc.paper.scene.ScenePose
import ru.arc.paper.scene.SpatialControlController
import ru.arc.paper.scene.SpatialControlFrame
import ru.arc.paper.scene.SpatialInputReason
import ru.arc.paper.scene.SpatialSceneKey
import ru.arc.text.LocalizedMiniMessage
import ru.arc.util.Logging.warn
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionException
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

internal data class BuilderConstructionSiteDisplaySettings(
    val enabled: Boolean,
    val outlineEnabled: Boolean,
    val outlineMaterial: Material,
    val outlineThickness: Float,
    val glowColor: Color,
    val panelEnabled: Boolean,
    val panelFace: BuilderConstructionSitePanelFace,
    val panelHeightOffset: Double,
    val panelFrontOffset: Double,
    val panelInteractionWidth: Float,
    val panelInteractionHeight: Float,
    val panelLineWidth: Int,
    val panelBackgroundColor: Color,
    val viewRange: Double,
    val defaultLocale: String,
    val panelAppearance: BuilderPlaqueAppearance = BuilderPlaqueAppearance(panelBackgroundColor, glowColor = glowColor),
)

internal fun BuilderToolsConfig.constructionSiteDisplaySettings() = BuilderConstructionSiteDisplaySettings(
    enabled = constructionSiteEnabled,
    outlineEnabled = constructionSiteOutlineEnabled,
    outlineMaterial = constructionSiteOutlineMaterial,
    outlineThickness = constructionSiteOutlineThickness,
    glowColor = Color.fromRGB(constructionSiteGlowColor.removePrefix("#").toInt(16)),
    panelEnabled = constructionSitePanelEnabled,
    panelFace = constructionSitePanelFace,
    panelHeightOffset = constructionSitePanelHeightOffset,
    panelFrontOffset = constructionSitePanelFrontOffset,
    panelInteractionWidth = constructionSitePanelInteractionWidth,
    panelInteractionHeight = constructionSitePanelInteractionHeight,
    panelLineWidth = constructionSitePanelLineWidth,
    panelBackgroundColor = plaqueAppearance().background,
    viewRange = constructionSiteViewRange,
    defaultLocale = defaultLocaleTag,
    panelAppearance = plaqueAppearance(),
)

internal data class BuilderConstructionSiteDisplayModel(
    val worldId: UUID,
    val edges: List<BuilderDisplayEdge>,
    val panels: Map<BuilderConstructionSitePanelFace, BuilderSitePanelPlacement>,
)

internal data class BuilderSitePanelPlacement(
    val x: Double,
    val y: Double,
    val z: Double,
    val yaw: Float,
)

internal object BuilderConstructionSiteDisplayLayout {
    fun create(
        project: BuilderConstructionProjectRecord,
        settings: BuilderConstructionSiteDisplaySettings,
        panelHeight: Double = Double.POSITIVE_INFINITY,
    ): BuilderConstructionSiteDisplayModel {
        val positions = project.steps.map { it.change.position }
        require(positions.isNotEmpty())
        val worldId = positions.first().worldId
        require(positions.all { it.worldId == worldId })
        val y = (project.siteAnchor?.y ?: positions.minOf { it.y }) + settings.panelHeightOffset
        val occupied = project.steps.mapNotNull { step ->
            when (step.change.afterBlockData) {
                "minecraft:air", "minecraft:cave_air", "minecraft:void_air",
                "minecraft:barrier", "minecraft:structure_void" -> null
                else -> step.change.position
            }
        }
        // Center all four signs on the actual walls, ignoring empty margins, paths and high roofs.
        val band = occupied.filter { block ->
            block.y + 1.0 > y - BuilderWorldPlaque.VERTICAL_PADDING &&
                block.y < y + panelHeight + BuilderWorldPlaque.VERTICAL_PADDING + BuilderWorldPlaque.MAX_UPWARD_SHIFT
        }
        val walls = bounds(band.ifEmpty { occupied.ifEmpty { positions } })
        // On tiny builds the perpendicular labels would cross through one another.
        val radius = max(settings.panelInteractionWidth.toDouble(), BuilderWorldPlaque.visualWidth(settings.panelLineWidth)) / 2 +
            BuilderWorldPlaque.MAX_SIDE_SHIFT
        val shortfall = radius - max(walls.maxX - walls.minX, walls.maxZ - walls.minZ) / 2
        val gap = max(settings.panelFrontOffset, shortfall + BuilderWorldPlaque.HIT_PADDING)
        val panels = BuilderConstructionSitePanelFace.entries.associateWith { face ->
            val (x, z) = panelCenter(walls, face, gap)
            BuilderSitePanelPlacement(x, y, z, face.yaw)
        }
        return BuilderConstructionSiteDisplayModel(
            worldId = worldId,
            edges = BuilderDisplayGeometry.bounds(positions, settings.outlineThickness),
            panels = panels,
        )
    }

    fun nearestFace(
        project: BuilderConstructionProjectRecord,
        viewerX: Double,
        viewerZ: Double,
    ): BuilderConstructionSitePanelFace = nearestFace(project.siteAnchor?.let(::listOf) ?: project.steps.map { it.change.position }, viewerX, viewerZ)

    fun nearestFace(
        positions: List<BuilderBlockPos>,
        viewerX: Double,
        viewerZ: Double,
    ): BuilderConstructionSitePanelFace {
        val bounds = bounds(positions)
        return BuilderConstructionSitePanelFace.entries.minBy { face ->
            val (panelX, panelZ) = panelCenter(bounds, face, frontOffset = 0.0)
            val deltaX = viewerX - panelX
            val deltaZ = viewerZ - panelZ
            deltaX * deltaX + deltaZ * deltaZ
        }
    }

    fun panelPlacement(
        positions: List<BuilderBlockPos>,
        face: BuilderConstructionSitePanelFace,
        heightOffset: Double,
        frontOffset: Double,
        occupiedPositions: Iterable<BuilderBlockPos> = positions,
        panelWidth: Double = 0.0,
        panelHeight: Double = Double.POSITIVE_INFINITY,
    ): BuilderSitePanelPlacement {
        val anchorBounds = bounds(positions)
        var (x, z) = panelCenter(anchorBounds, face, frontOffset)
        val y = anchorBounds.minY + heightOffset
        // Only actual blocks in the plaque's swept band can obstruct it. A low path, an
        // overhanging roof or empty schematic margins must not move the label away from the wall.
        // Include Core's bounded up/side fallback, so its later real-world escape stays ghost-safe.
        val halfWidth = panelWidth / 2.0 + BuilderWorldPlaque.MAX_SIDE_SHIFT
        val minY = y - BuilderWorldPlaque.VERTICAL_PADDING
        val maxY = y + panelHeight + BuilderWorldPlaque.VERTICAL_PADDING + BuilderWorldPlaque.MAX_UPWARD_SHIFT
        for (occupied in occupiedPositions) {
            if (panelHeight.isFinite() && (occupied.y + 1.0 <= minY || occupied.y >= maxY)) continue
            when (face) {
                BuilderConstructionSitePanelFace.MIN_X -> if (z + halfWidth > occupied.z && z - halfWidth < occupied.z + 1.0)
                    x = min(x, occupied.x - frontOffset)
                BuilderConstructionSitePanelFace.MAX_X -> if (z + halfWidth > occupied.z && z - halfWidth < occupied.z + 1.0)
                    x = max(x, occupied.x + 1.0 + frontOffset)
                BuilderConstructionSitePanelFace.MIN_Z -> if (x + halfWidth > occupied.x && x - halfWidth < occupied.x + 1.0)
                    z = min(z, occupied.z - frontOffset)
                BuilderConstructionSitePanelFace.MAX_Z -> if (x + halfWidth > occupied.x && x - halfWidth < occupied.x + 1.0)
                    z = max(z, occupied.z + 1.0 + frontOffset)
            }
        }
        return BuilderSitePanelPlacement(x, y, z, face.yaw)
    }

    private data class Bounds(
        val minX: Double,
        val minY: Double,
        val minZ: Double,
        val maxX: Double,
        val maxZ: Double,
    )

    private fun bounds(positions: List<BuilderBlockPos>): Bounds {
        require(positions.isNotEmpty())
        return Bounds(
            minX = positions.minOf { it.x }.toDouble(),
            minY = positions.minOf { it.y }.toDouble(),
            minZ = positions.minOf { it.z }.toDouble(),
            maxX = positions.maxOf { it.x } + 1.0,
            maxZ = positions.maxOf { it.z } + 1.0,
        )
    }

    private fun panelCenter(
        bounds: Bounds,
        face: BuilderConstructionSitePanelFace,
        frontOffset: Double,
    ): Pair<Double, Double> {
        val centerX = (bounds.minX + bounds.maxX) / 2.0
        val centerZ = (bounds.minZ + bounds.maxZ) / 2.0
        return when (face) {
            BuilderConstructionSitePanelFace.MIN_X -> bounds.minX - frontOffset to centerZ
            BuilderConstructionSitePanelFace.MAX_X -> bounds.maxX + frontOffset to centerZ
            BuilderConstructionSitePanelFace.MIN_Z -> centerX to bounds.minZ - frontOffset
            BuilderConstructionSitePanelFace.MAX_Z -> centerX to bounds.maxZ + frontOffset
        }
    }
}

/** Global, non-persistent construction-site outline and right-click control panel. */
internal class BuilderConstructionSiteDisplayManager(
    private val plugin: JavaPlugin,
    private val settings: BuilderConstructionSiteDisplaySettings,
    private val messages: LocalizedMiniMessage,
    private val projectLookup: (UUID) -> BuilderConstructionProjectRecord?,
    private val onInspect: (Player, BuilderConstructionProjectRecord) -> Unit,
    private val canReopen: (Player, UUID) -> Boolean = { _, _ -> false },
    private val displays: PaperPacketDisplays = PaperPacketDisplays(plugin, "construction-sites"),
    private val space: PaperSpatialSpace = PaperSpatialSpace(),
    private val planningTasks: BuilderPlanningTasks,
) : Listener, AutoCloseable {
    /** A new immutable source rotates native input IDs; progress updates retain this identity. */
    private class SitePanelContext
    private class ModelCalculation(val source: BuilderConstructionProjectRecord)

    private data class Scene(
        var project: BuilderConstructionProjectRecord,
        var model: BuilderConstructionSiteDisplayModel,
        val outline: PacketDisplayScene<Int>,
        val plaques: Map<BuilderConstructionSitePanelFace, BuilderWorldPlaque>,
        var context: SitePanelContext = SitePanelContext(),
    )

    private fun panelKey(projectId: UUID, face: BuilderConstructionSitePanelFace) =
        SpatialSceneKey("$projectId:${face.name}")

    private val SpatialSceneKey.projectId get() = UUID.fromString(value.substringBefore(':'))
    private val SpatialSceneKey.face get() = BuilderConstructionSitePanelFace.valueOf(value.substringAfter(':'))

    private val projectKey = NamespacedKey(plugin, "construction_site_project")
    private val scenes = mutableMapOf<UUID, Scene>()
    private val pendingModels = mutableMapOf<UUID, ModelCalculation>()
    private val reconciling = mutableSetOf<UUID>()
    private var closed = false
    private val audience = SceneAudience.Public()
    private val actionDiagnostics = BuilderActionDiagnostics()
    private val outlineStyle = SceneDisplayStyle(
        brightness = Display.Brightness(15, 15),
        viewRange = (settings.viewRange / 64.0).toFloat(),
        glowing = true,
        glowColor = settings.glowColor,
    )
    private var panelAppearance = settings.panelAppearance

    fun updatePlaqueAppearance(next: BuilderPlaqueAppearance): Int {
        panelAppearance = next
        return scenes.values.count { scene ->
            scene.plaques.values.forEach { it.updateAppearance(next) }
            scene.plaques.isNotEmpty()
        }
    }
    private val controls = PaperSpatialControls(plugin, displays, object : SpatialControlController<SitePanelContext, Unit>() {
        override fun current(player: Player, scene: SpatialSceneKey): SpatialControlFrame<SitePanelContext, Unit>? {
            val projectId = scene.projectId
            val shown = scenes[projectId] ?: return null
            val project = projectLookup(projectId)?.takeUnless(BuilderConstructionProjectRecord::terminal)
            if (project == null) { remove(projectId); return null }
            if (closed || !sameSource(shown.project, project)) return null
            return shown.plaques[scene.face]?.controls(shown.context)
        }

        override fun activate(player: Player, scene: SpatialSceneKey, context: SitePanelContext, action: Unit) {
            val fresh = current(player, scene) ?: return
            if (fresh.context !== context) return
            val project = projectLookup(scene.projectId)?.takeUnless(BuilderConstructionProjectRecord::terminal) ?: return
            onInspect(player, project)
        }

        override fun inputFailed(player: Player, scene: SpatialSceneKey, context: SitePanelContext, failure: Exception) {
            val projectId = scene.projectId
            if (scenes[projectId]?.context === context) remove(projectId)
        }

        override fun inputObserved(player: Player, scene: SpatialSceneKey, context: SitePanelContext,
            action: Unit?, accepted: Boolean, reason: SpatialInputReason) {
            val shown = scenes[scene.projectId] ?: return
            // Core already checked the live target, reach, visibility and main hand before deduplication.
            // Closing this project's menu separates two gestures even inside the 250 ms window.
            if (reason == SpatialInputReason.DUPLICATE && canReopen(player, scene.projectId)) {
                activate(player, scene, context, Unit)
                return
            }
            val world = Bukkit.getWorld(shown.model.worldId) ?: return
            val panel = shown.model.panels.getValue(scene.face)
            actionDiagnostics.spatialInput(player, "construction_plaque", scene.value,
                Location(world, panel.x, panel.y, panel.z),
                accepted, reason.name.lowercase(), operationId = shown.project.projectId)
        }
    })

    init {
        Bukkit.getPluginManager().registerEvents(this, plugin)
        removeLoadedOrphans()
    }

    fun upsert(project: BuilderConstructionProjectRecord) {
        if (closed || !settings.enabled || project.terminal) {
            remove(project.projectId)
            return
        }
        val previous = scenes[project.projectId]
        if (previous != null && sameSource(previous.project, project)) {
            pendingModels.remove(project.projectId)
            applyModel(project, previous.model)
            return
        }
        if (pendingModels[project.projectId]?.let { sameSource(it.source, project) } == true) return
        val calculation = ModelCalculation(project)
        pendingModels[project.projectId] = calculation
        // Count/percent only grow in width; reserve their completed form once per immutable source.
        val panelHeight = max(
            BuilderWorldPlaque.visualHeight(panelText(project), settings.panelLineWidth),
            BuilderWorldPlaque.visualHeight(panelText(project.copy(cursor = project.steps.size)), settings.panelLineWidth),
        )
        planningTasks.compute { BuilderConstructionSiteDisplayLayout.create(project, settings, panelHeight) }.thenCompose { model ->
            planningTasks.onMain {
                if (!closed && pendingModels[project.projectId] === calculation) {
                    pendingModels.remove(project.projectId)
                    val current = projectLookup(project.projectId)?.takeUnless(BuilderConstructionProjectRecord::terminal)
                    when {
                        current == null -> remove(project.projectId)
                        sameSource(project, current) -> applyModel(current, model)
                        else -> upsert(current)
                    }
                }
            }
        }.whenComplete { _, failure ->
            if (failure != null) planningTasks.onMain {
                if (!closed && pendingModels[project.projectId] === calculation) {
                    remove(project.projectId)
                    val cause = if (failure is CompletionException) failure.cause ?: failure else failure
                    if (cause !is CancellationException) {
                        warn("Builder construction site display failed for {}: {}", project.projectId, cause.message)
                    }
                }
            }
        }
    }

    private fun applyModel(project: BuilderConstructionProjectRecord, model: BuilderConstructionSiteDisplayModel) {
        if (!reconciling.add(project.projectId)) return
        try {
            runCatching { upsertChecked(project.validatedProgress(), model) }.onFailure { failure ->
                remove(project.projectId)
                warn("Builder construction site display failed for {}: {}", project.projectId, failure.message)
            }
        } finally {
            reconciling.remove(project.projectId)
        }
    }

    fun remove(projectId: UUID) {
        pendingModels.remove(projectId)
        scenes.remove(projectId)?.let { scene ->
            try {
                scene.plaques.keys.forEach { face -> controls.clear(panelKey(projectId, face)) }
            } finally {
                try { scene.plaques.values.forEach { it.close() } } finally { scene.outline.close() }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkLoad(event: ChunkLoadEvent) {
        if (closed || !settings.enabled) return
        val chunk = event.chunk
        // Migration-only ownership tag: Core's current native targets use its own registry.
        removeChunkOrphans(chunk)
        val projects = scenes.entries
            .asSequence()
            .filter { (_, scene) ->
                scene.model.worldId == chunk.world.uid && scene.model.touches(chunk.x, chunk.z)
            }
            .mapNotNull { (projectId, _) -> projectLookup(projectId) }
            .filterNot(BuilderConstructionProjectRecord::terminal)
            .toList()
        projects.forEach(::upsert)
    }

    private fun upsertChecked(project: BuilderConstructionProjectRecord, model: BuilderConstructionSiteDisplayModel) {
        val previous = scenes[project.projectId]
        val unchangedSource = previous != null && sameSource(previous.project, project)
        val world = Bukkit.getWorld(model.worldId) ?: return
        val scene = previous ?: Scene(
            project,
            model,
            PacketDisplayScene(displays),
            if (settings.panelEnabled) model.panels.mapValues {
                BuilderWorldPlaque(displays, space, BuilderWorldPlaqueStyle(
                    settings.panelInteractionWidth, settings.panelInteractionHeight, settings.panelLineWidth,
                    settings.panelBackgroundColor, settings.glowColor, settings.viewRange,
                    panelAppearance,
                ), audience)
            } else emptyMap(),
        ).also { created ->
            scenes[project.projectId] = created
            created.plaques.forEach { (face, plaque) ->
                plaque.refreshWith {
                    if (scenes[project.projectId] === created && !closed) {
                        runCatching {
                            val current = projectLookup(project.projectId)?.takeUnless(BuilderConstructionProjectRecord::terminal)
                            if (current == null) remove(project.projectId)
                            else if (sameSource(created.project, current)) {
                                plaque.refresh()
                                controls.apply(panelKey(project.projectId, face), plaque.controls(created.context))
                            }
                        }.onFailure { failure ->
                            remove(project.projectId)
                            warn("Builder construction site refresh failed for {}: {}", project.projectId, failure.message)
                        }
                    }
                }
            }
        }
        if (!unchangedSource) scene.context = SitePanelContext()
        scene.project = project
        scene.model = model
        if (!unchangedSource || !scene.outline.isValid()) {
            val blockData = settings.outlineMaterial.createBlockData()
            scene.outline.apply(SceneFrame(
                if (settings.outlineEnabled) model.edges.mapIndexed { index, edge -> ScenePart.Block(
                    index,
                    ScenePose(Location(world, edge.x, edge.y, edge.z), Transformation(
                        Vector3f(), Quaternionf(), Vector3f(edge.scaleX, edge.scaleY, edge.scaleZ), Quaternionf(),
                    )),
                    outlineStyle,
                    blockData,
                ) } else emptyList(),
                audience,
            ))
        }
        if (scene.plaques.isEmpty()) return
        val text = panelText(project)
        scene.plaques.forEach { (face, plaque) ->
            val panel = model.panels.getValue(face)
            plaque.update(Location(world, panel.x, panel.y, panel.z, panel.yaw, 0f), text)
            controls.apply(panelKey(project.projectId, face), plaque.controls(scene.context))
        }
    }

    private fun sameSource(first: BuilderConstructionProjectRecord, second: BuilderConstructionProjectRecord): Boolean =
        first.plan === second.plan && first.steps === second.steps && first.siteAnchor == second.siteAnchor &&
            first.sitePanelFace == second.sitePanelFace

    private fun panelText(project: BuilderConstructionProjectRecord): Component {
        val title = project.projectTitle ?: project.plan.bookBuildingId
        val name = title?.let { messages.literal(BuildBookItems.compactTitle(it, 24)) }
            ?: messages.render("construction.site.unknown-name", settings.defaultLocale)
        val percent = (project.cursor.toLong() * 100L / project.steps.size).toInt()
        return messages.render(
            "construction.site.panel",
            settings.defaultLocale,
            mapOf(
                "name" to name,
                "count" to messages.literal(project.cursor),
                "total" to messages.literal(project.steps.size),
                "percent" to messages.literal(percent),
            ),
        )
    }

    private fun BuilderConstructionSiteDisplayModel.touches(chunkX: Int, chunkZ: Int): Boolean =
        edges.any { edge -> edge.x.chunkCoordinate() == chunkX && edge.z.chunkCoordinate() == chunkZ } ||
            panels.values.any { it.x.chunkCoordinate() == chunkX && it.z.chunkCoordinate() == chunkZ }

    private fun Double.chunkCoordinate(): Int = floor(this).toInt() shr 4

    private fun removeLoadedOrphans() {
        val worlds = Bukkit.getWorlds().toList()
        var worldIndex = 0
        var chunks = emptyArray<Chunk>()
        var chunkIndex = 0
        var entities = emptyArray<Entity>()
        var entityIndex = 0
        planningTasks.capture({ !closed }) {
            when {
                entityIndex < entities.size -> removeOrphan(entities[entityIndex++])
                chunkIndex < chunks.size -> {
                    val chunk = chunks[chunkIndex++]
                    entities = if (chunk.world.isChunkLoaded(chunk.x, chunk.z)) chunk.entities else emptyArray()
                    entityIndex = 0
                }
                worldIndex < worlds.size -> {
                    chunks = worlds[worldIndex++].loadedChunks
                    chunkIndex = 0
                }
                else -> return@capture true
            }
            false
        }
    }

    private fun removeChunkOrphans(chunk: Chunk) {
        var entities: Array<Entity>? = null
        var cursor = 0
        planningTasks.capture({ !closed }) {
            val captured = entities
            if (captured == null) {
                entities = if (chunk.world.isChunkLoaded(chunk.x, chunk.z)) chunk.entities else emptyArray()
                false
            } else if (cursor < captured.size) {
                removeOrphan(captured[cursor++])
                false
            } else true
        }
    }

    private fun removeOrphan(entity: Entity) {
        if (entity.isValid && entity.persistentDataContainer.has(projectKey, PersistentDataType.STRING)) entity.remove()
    }

    override fun close() {
        if (closed) return
        closed = true
        HandlerList.unregisterAll(this)
        pendingModels.clear()
        scenes.keys.toList().forEach(::remove)
        controls.close()
        displays.close()
    }
}
