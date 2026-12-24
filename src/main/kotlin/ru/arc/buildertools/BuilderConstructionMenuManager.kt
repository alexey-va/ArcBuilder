package ru.arc.buildertools

import dev.lone.itemsadder.api.CustomStack
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.autobuild.BuildBookItems
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.menu.MenuContract
import ru.arc.menu.MenuElementId
import ru.arc.menu.MenuId
import ru.arc.paper.menu.PaperMenuConfiguration
import ru.arc.paper.menu.PaperMenuConfigurationParser
import ru.arc.paper.menu.PaperMenuContent
import ru.arc.paper.menu.PaperMenuEntry
import ru.arc.paper.menu.PaperMenuItemsAdderResolver
import ru.arc.paper.menu.PaperMenuItemFactory
import ru.arc.paper.menu.PaperMenuRuntime
import ru.arc.text.LocalizedMiniMessage
import ru.arc.util.Logging.warn
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionException

/** Pure immutable suffix index: one full scan per step list, then at most one lookup per exact item prototype. */
internal class BuilderConstructionMaterialIndex private constructor(private val entries: List<Entry>) {
    private data class Entry(val prototype: BuilderItemAmount, val positions: IntArray, val totals: IntArray)

    fun remaining(cursor: Int): List<BuilderItemAmount> = entries.mapNotNull { entry ->
        val found = entry.positions.binarySearch(cursor)
        val first = if (found >= 0) found else -found - 1
        if (first == entry.positions.size) return@mapNotNull null
        val used = if (first == 0) 0 else entry.totals[first - 1]
        entry.positions[first] to entry.prototype.copy(amount = entry.totals.last() - used).validated()
    }.sortedWith(compareBy<Pair<Int, BuilderItemAmount>> { it.second.materialKey }.thenBy { it.first }).map { it.second }

    companion object {
        fun build(steps: List<BuilderConstructionStep>): BuilderConstructionMaterialIndex {
            data class Accumulator(val prototype: BuilderItemAmount, val positions: MutableList<Int>, val totals: MutableList<Int>)
            val items = linkedMapOf<Pair<String, String>, Accumulator>()
            steps.forEachIndexed { index, step ->
                val amount = step.requiredMaterial ?: return@forEachIndexed
                val entry = items.getOrPut(amount.itemBase64 to amount.materialKey) { Accumulator(amount, mutableListOf(), mutableListOf()) }
                entry.positions += index
                entry.totals += Math.addExact(entry.totals.lastOrNull() ?: 0, amount.amount)
            }
            return BuilderConstructionMaterialIndex(items.values.map { Entry(it.prototype, it.positions.toIntArray(), it.totals.toIntArray()) })
        }
    }
}

internal data class BuilderConstructionMenuSettings(
    val rows: Int,
    val refreshPeriodTicks: Long,
    val backgroundItem: String,
    val backgroundFallback: Material,
    val overviewSlot: Int,
    val progressSlot: Int,
    val resourcesSlot: Int,
    val controlSlot: Int,
    val overviewMaterial: Material,
    val progressMaterial: Material,
    val resourcesMaterial: Material,
    val pauseMaterial: Material,
    val resumeMaterial: Material,
    val unavailableMaterial: Material,
    val maxResourceLines: Int,
)

internal fun BuilderToolsConfig.constructionMenuSettings() = BuilderConstructionMenuSettings(
    rows = constructionSiteMenuRows,
    refreshPeriodTicks = constructionSiteMenuRefreshPeriodTicks,
    backgroundItem = constructionSiteMenuBackgroundItem,
    backgroundFallback = constructionSiteMenuBackgroundFallback,
    overviewSlot = constructionSiteMenuOverviewSlot,
    progressSlot = constructionSiteMenuProgressSlot,
    resourcesSlot = constructionSiteMenuResourcesSlot,
    controlSlot = constructionSiteMenuControlSlot,
    overviewMaterial = constructionSiteMenuOverviewMaterial,
    progressMaterial = constructionSiteMenuProgressMaterial,
    resourcesMaterial = constructionSiteMenuResourcesMaterial,
    pauseMaterial = constructionSiteMenuPauseMaterial,
    resumeMaterial = constructionSiteMenuResumeMaterial,
    unavailableMaterial = constructionSiteMenuUnavailableMaterial,
    maxResourceLines = constructionSiteMaxMaterialLines,
)

/** Owns live construction-menu sessions, semantic actions and periodic refresh. */
internal class BuilderConstructionMenuManager(
    private val plugin: JavaPlugin,
    private val settings: BuilderConstructionMenuSettings,
    private val messages: LocalizedMiniMessage,
    private val taskScope: LifecycleTaskScope,
    private val projectLookup: (UUID) -> BuilderConstructionProjectRecord?,
    private val canControl: (Player, BuilderConstructionProjectRecord) -> Boolean,
    private val requestPaused: (Player, UUID, Boolean) -> Boolean,
    private val requestCancelled: (Player, UUID) -> Boolean = { _, _ -> false },
    private val canCancel: (BuilderConstructionProjectRecord) -> Boolean = { false },
    private val canBuildInstantly: (Player) -> Boolean,
    private val requestInstant: (Player, UUID) -> Boolean,
    private val planningTasks: BuilderPlanningTasks,
) : Listener, AutoCloseable {
    private data class ResourceModel(val source: BuilderConstructionProjectRecord, val index: BuilderConstructionMaterialIndex)
    private class ResourceCalculation(val source: BuilderConstructionProjectRecord, var ready: ResourceModel?)
    private data class PendingOpen(val projectId: UUID, val apply: () -> Unit)
    private val configuration = loadConfiguration()
    private val menus = PaperMenuRuntime(plugin, BukkitTaskScheduler(plugin), configuration)
    private val items = PaperMenuItemFactory(
        externalItems = PaperMenuItemsAdderResolver(
            isAvailable = { Bukkit.getPluginManager().isPluginEnabled("ItemsAdder") },
            lookup = { id -> CustomStack.getInstance(id)?.itemStack },
        ),
    )
    private val viewers = mutableMapOf<UUID, UUID>()
    private val lastClosed = mutableMapOf<UUID, UUID>()
    private val cancelConfirmations = mutableMapOf<UUID, UUID>()
    private val resourceIndexes = mutableMapOf<UUID, ResourceCalculation>()
    private val pendingOpens = mutableMapOf<UUID, PendingOpen>()
    private var closed = false

    init {
        Bukkit.getPluginManager().registerEvents(this, plugin)
        checkNotNull(taskScope.runTimer(settings.refreshPeriodTicks, settings.refreshPeriodTicks, ::refreshViewers)) {
            "Builder construction menu refresh task scope is inactive"
        }
    }

    fun open(player: Player, project: BuilderConstructionProjectRecord) {
        if (closed || project.terminal) return
        val current = projectLookup(project.projectId)?.takeUnless(BuilderConstructionProjectRecord::terminal) ?: return
        val playerId = player.uniqueId
        if (viewers[playerId] == current.projectId && menus.session(player)?.menuId == MENU_ID) return
        cancelConfirmations.remove(player.uniqueId)
        // Open/close events invalidate the request even if Paper wraps the same inventory again.
        lastClosed.remove(playerId)
        val worldId = player.world.uid
        lateinit var request: PendingOpen
        request = PendingOpen(current.projectId) {
            if (!closed && player.isOnline && player.world.uid == worldId && pendingOpens[playerId] === request &&
                projectLookup(current.projectId)?.takeUnless(BuilderConstructionProjectRecord::terminal)?.steps === current.steps
            ) {
                pendingOpens.remove(playerId)
                menus.open(player, MENU_ID) { content(player, current.projectId) }
                viewers[playerId] = current.projectId
            } else pendingOpens.remove(playerId, request)
        }
        pendingOpens[playerId] = request
        val resources = resources(current)
        if (resources.ready?.source?.steps === current.steps) request.apply()
    }

    fun refreshProject(projectId: UUID) {
        viewers.filterValues { it == projectId }.keys.toList().forEach(::refreshViewer)
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        pendingOpens.remove(event.player.uniqueId)
        viewers.remove(event.player.uniqueId)
        lastClosed.remove(event.player.uniqueId)
        cancelConfirmations.remove(event.player.uniqueId)
    }

    @EventHandler
    fun onInventoryOpen(event: InventoryOpenEvent) {
        lastClosed.remove(event.player.uniqueId)
        pendingOpens.remove(event.player.uniqueId)
    }

    @EventHandler
    fun onInventoryClose(event: InventoryCloseEvent) {
        val playerId = event.player.uniqueId
        pendingOpens.remove(playerId)
        viewers.remove(playerId)?.let { lastClosed[playerId] = it }
    }

    /** Only a close of the same project's window can turn a paired native packet into a new click. */
    fun canReopen(player: Player, projectId: UUID): Boolean = lastClosed[player.uniqueId] == projectId

    @EventHandler
    fun onWorldChange(event: PlayerChangedWorldEvent) {
        lastClosed.remove(event.player.uniqueId)
        pendingOpens.remove(event.player.uniqueId)
    }

    private fun content(player: Player, projectId: UUID): PaperMenuContent {
        val current = requireNotNull(projectLookup(projectId)?.takeUnless(BuilderConstructionProjectRecord::terminal)) {
            "Construction project '$projectId' is no longer available"
        }
        val ready = checkNotNull(resourceIndexes[projectId]?.ready)
        val project = current.takeIf { it.steps === ready.source.steps } ?: ready.source
        val values = values(player, project)
        val layout = configuration.catalog.require(MENU_ID)
        return PaperMenuContent(
            title = messages.render(
                "construction.site.menu.title",
                locale(player),
                mapOf("name" to projectName(project, locale(player))),
            ),
            background = items.create(
                configuration.template(requireNotNull(layout.backgroundTemplate)),
                Component.empty(),
                emptyList(),
            ),
            elements = buildMap {
                put(
                    OVERVIEW,
                    entry(
                        OVERVIEW,
                        "overview",
                        messages.render("construction.site.menu.overview.name", locale(player), values),
                        messages.renderLines("construction.site.menu.overview.lore", locale(player), values),
                        enabled = false,
                    ),
                )
                put(
                    PROGRESS,
                    entry(
                        PROGRESS,
                        "progress",
                        messages.render("construction.site.menu.progress.name", locale(player), values),
                        messages.renderLines("construction.site.menu.progress.lore", locale(player), values),
                        enabled = false,
                    ),
                )
                put(
                    RESOURCES,
                    entry(
                        RESOURCES,
                        "resources",
                        messages.render("construction.site.menu.resources.name", locale(player), values),
                        resourceLore(player, project, values),
                        enabled = false,
                    ),
                )
                put(CONTROL, controlEntry(player, project, values))
                if (canControl(player, project) && canCancel(project)) {
                    val path = if (cancelConfirmations[player.uniqueId] == projectId) "cancel-confirm" else "cancel"
                    put(CANCEL, entry(CANCEL, "cancel",
                        messages.render("construction.site.menu.$path.name", locale(player), values),
                        messages.renderLines("construction.site.menu.$path.lore", locale(player), values),
                    ) { click ->
                        val current = projectLookup(projectId)
                        if (current != null && canControl(click.player, current) && canCancel(current)) {
                            if (cancelConfirmations[click.player.uniqueId] == projectId) {
                                if (requestCancelled(click.player, projectId)) {
                                    cancelConfirmations.remove(click.player.uniqueId)
                                    click.player.closeInventory()
                                }
                            } else {
                                cancelConfirmations[click.player.uniqueId] = projectId
                                refreshViewer(click.player.uniqueId)
                            }
                        }
                    })
                }
                if (canBuildInstantly(player)) put(INSTANT, instantEntry(player, project, values))
            },
        )
    }

    private fun instantEntry(
        player: Player,
        project: BuilderConstructionProjectRecord,
        values: Map<String, Component>,
    ): PaperMenuEntry = entry(
        INSTANT,
        "instant",
        messages.render("construction.site.menu.instant.name", locale(player), values),
        messages.renderLines("construction.site.menu.instant.lore", locale(player), values),
    ) { click ->
        if (canBuildInstantly(click.player) && requestInstant(click.player, project.projectId)) {
            click.player.playSound(click.player.location, Sound.UI_BUTTON_CLICK, 0.7f, 1.35f)
        }
        refreshViewer(click.player.uniqueId)
    }

    private fun controlEntry(
        player: Player,
        project: BuilderConstructionProjectRecord,
        values: Map<String, Component>,
    ): PaperMenuEntry {
        val (path, template) = when {
            project.instantBuildRequestedBy != null -> "unavailable" to "unavailable"
            !canControl(player, project) -> "readonly" to "unavailable"
            project.state == BuilderConstructionProjectState.PAUSED -> "resume" to "resume"
            BuilderConstructionPausePolicy.canRequestPause(project.state) -> "pause" to "pause"
            else -> "unavailable" to "unavailable"
        }
        return entry(
            CONTROL,
            template,
            messages.render("construction.site.menu.control.$path.name", locale(player), values),
            messages.renderLines("construction.site.menu.control.$path.lore", locale(player), values),
        ) { click -> toggle(click.player, project.projectId) }
    }

    private fun entry(
        element: MenuElementId,
        template: String,
        name: Component,
        lore: List<Component>,
        enabled: Boolean = true,
        click: (ru.arc.paper.menu.PaperMenuClickContext) -> Unit = {},
    ): PaperMenuEntry = PaperMenuEntry(
        item = items.create(configuration.templates.getValue(template), name, lore),
        enabled = enabled,
        onClick = click,
    )

    private fun toggle(player: Player, projectId: UUID) {
        val project = projectLookup(projectId)?.takeUnless(BuilderConstructionProjectRecord::terminal)
        if (project == null) {
            player.closeInventory()
            return
        }
        if (!canControl(player, project)) {
            refreshViewer(player.uniqueId)
            return
        }
        val pause = when {
            BuilderConstructionPausePolicy.canRequestPause(project.state) -> true
            project.state == BuilderConstructionProjectState.PAUSED -> false
            else -> return
        }
        if (requestPaused(player, project.projectId, pause)) {
            player.playSound(player.location, Sound.UI_BUTTON_CLICK, 0.7f, if (pause) 0.85f else 1.2f)
        }
        refreshViewer(player.uniqueId)
    }

    private fun refreshViewers() {
        if (closed) return
        viewers.keys.toList().forEach(::refreshViewer)
        // Projects are retained only while visible or opening, so completed projects cannot accumulate full indexes.
        val visible = viewers.values.toSet() + pendingOpens.values.map(PendingOpen::projectId)
        resourceIndexes.keys.retainAll(visible)
    }

    private fun refreshViewer(viewerId: UUID) {
        val player = Bukkit.getPlayer(viewerId)?.takeIf(Player::isOnline)
        val projectId = viewers[viewerId]
        if (player == null || projectId == null) {
            viewers.remove(viewerId)
            return
        }
        val session = menus.session(player)
        if (session == null || session.menuId != MENU_ID) {
            viewers.remove(viewerId)
            return
        }
        val project = projectLookup(projectId)?.takeUnless(BuilderConstructionProjectRecord::terminal)
        if (project == null) {
            session.close()
            viewers.remove(viewerId)
            resourceIndexes.remove(projectId)
            return
        }
        if (resources(project).ready?.source?.steps !== project.steps) return
        session.requestRefresh()
    }

    private fun resources(project: BuilderConstructionProjectRecord): ResourceCalculation {
        val previous = resourceIndexes[project.projectId]
        if (previous?.source?.steps === project.steps) return previous
        val calculation = ResourceCalculation(project, previous?.ready)
        resourceIndexes[project.projectId] = calculation
        planningTasks.compute { BuilderConstructionMaterialIndex.build(project.steps) }.thenCompose { index ->
            planningTasks.onMain {
                if (!closed && resourceIndexes[project.projectId] === calculation) {
                    val current = projectLookup(project.projectId)
                    if (current != null && !current.terminal && current.steps === project.steps) {
                        calculation.ready = ResourceModel(current, index)
                        pendingOpens.values.filter { it.projectId == project.projectId }.toList().forEach { it.apply() }
                        refreshProject(project.projectId)
                    } else {
                        resourceIndexes.remove(project.projectId, calculation)
                        pendingOpens.entries.removeIf { it.value.projectId == project.projectId }
                    }
                }
            }
        }.whenComplete { _, failure ->
            if (failure != null) planningTasks.onMain {
                if (!closed && resourceIndexes[project.projectId] === calculation) {
                    resourceIndexes.remove(project.projectId)
                    pendingOpens.entries.removeIf { it.value.projectId == project.projectId }
                    val cause = if (failure is CompletionException) failure.cause ?: failure else failure
                    if (cause !is CancellationException) {
                        warn("Builder construction resource index failed for {}: {}", project.projectId, cause.message)
                    }
                }
            }
        }
        return calculation
    }

    private fun resourceLore(
        player: Player,
        project: BuilderConstructionProjectRecord,
        values: Map<String, Component>,
    ): List<Component> {
        val lines = messages.renderLines("construction.site.menu.resources.lore", locale(player), values).toMutableList()
        val remaining = checkNotNull(resourceIndexes[project.projectId]?.ready).index.remaining(project.cursor)
        if (remaining.isEmpty()) {
            lines += messages.render("construction.site.menu.resources.none", locale(player))
        } else {
            remaining.take(settings.maxResourceLines).forEach { amount ->
                val material = Material.matchMaterial(amount.materialKey)
                    ?: BuilderItemCodec.decodePrototype(amount.itemBase64).type
                lines += messages.render(
                    "construction.site.menu.resources.line",
                    locale(player),
                    mapOf(
                        "material" to BuilderMaterialPresentation.label(player, material),
                        "amount" to messages.literal(amount.amount),
                    ),
                )
            }
            if (remaining.size > settings.maxResourceLines) {
                lines += messages.render(
                    "construction.site.menu.resources.more",
                    locale(player),
                    mapOf("count" to messages.literal(remaining.size - settings.maxResourceLines)),
                )
            }
        }
        if (project.state == BuilderConstructionProjectState.WAITING_MATERIALS) {
            val missing = checkNotNull(project.steps[project.cursor].requiredMaterial)
            val material = Material.matchMaterial(missing.materialKey)
                ?: BuilderItemCodec.decodePrototype(missing.itemBase64).type
            lines += Component.empty()
            lines += messages.render(
                "construction.site.menu.resources.missing",
                locale(player),
                mapOf(
                    "material" to BuilderMaterialPresentation.label(player, material),
                    "amount" to messages.literal(missing.amount),
                ),
            )
        }
        return lines
    }

    private fun values(player: Player, project: BuilderConstructionProjectRecord): Map<String, Component> {
        val first = project.steps.first().change.position
        val percent = project.cursor.toLong() * 100L / project.steps.size
        return mapOf(
            "name" to projectName(project, locale(player)),
            "owner" to messages.literal(project.playerName),
            "state" to messages.render(
                "construction.states.${BuilderConstructionPausePolicy.playerFacingState(project.state).name.lowercase(Locale.ROOT)}",
                locale(player),
            ),
            "count" to messages.literal(project.cursor),
            "total" to messages.literal(project.steps.size),
            "percent" to messages.literal(percent),
            "x" to messages.literal(first.x),
            "y" to messages.literal(first.y),
            "z" to messages.literal(first.z),
        )
    }

    private fun projectName(project: BuilderConstructionProjectRecord, locale: String): Component {
        val title = project.projectTitle ?: project.plan.bookBuildingId
        return title?.let { messages.literal(BuildBookItems.compactTitle(it, 28)) }
            ?: messages.render("construction.site.unknown-name", locale)
    }

    private fun locale(player: Player): String = BuilderLocalePolicy.localeTag(player)

    private fun loadConfiguration(): PaperMenuConfiguration = PaperMenuConfigurationParser.require(
        BuilderToolsConfiguration.builder(plugin.dataPath),
        "construction.site.menu.layouts",
        "construction.site.menu.templates",
        mapOf(MENU_ID to CONTRACT),
        requiredTemplates = setOf("resume", "unavailable"),
    )

    override fun close() {
        if (closed) return
        closed = true
        HandlerList.unregisterAll(this)
        menus.close()
        viewers.clear()
        lastClosed.clear()
        cancelConfirmations.clear()
        pendingOpens.clear()
        resourceIndexes.clear()
    }

    private companion object {
        val MENU_ID = MenuId.of("construction-site")
        val OVERVIEW = MenuElementId.of("overview")
        val PROGRESS = MenuElementId.of("progress")
        val RESOURCES = MenuElementId.of("resources")
        val CONTROL = MenuElementId.of("control")
        val INSTANT = MenuElementId.of("instant")
        val CANCEL = MenuElementId.of("cancel")
        val CONTRACT = MenuContract(requiredElements = setOf(OVERVIEW, PROGRESS, RESOURCES, CONTROL, INSTANT, CANCEL))
    }
}
