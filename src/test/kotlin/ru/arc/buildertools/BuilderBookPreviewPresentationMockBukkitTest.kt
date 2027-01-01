package ru.arc.buildertools

import com.sk89q.worldedit.math.BlockVector3
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Color
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.ItemStack
import ru.arc.autobuild.BuildBookCodec
import ru.arc.autobuild.BuildBookData
import ru.arc.autobuild.BuildBookPreviewAdjustment
import ru.arc.autobuild.BuildBookPreviewMove
import ru.arc.autobuild.BuildingManager
import ru.arc.autobuild.ConstructionSite
import ru.arc.autobuild.ConstructionSiteSnapshot
import ru.arc.autobuild.SystemBuildBookDefinition
import ru.arc.autobuild.schematicTestBuilding
import ru.arc.autobuild.schematicTestSnapshot
import ru.arc.config.ConfigManager
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.loadPlugin
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.scene.PaperSpatialSpace
import ru.arc.paper.api.ArcSchematicBlock
import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.api.ArcSchematicSnapshot
import ru.arc.text.LocalizedMiniMessage
import ru.ruscrafting.builder.paper.ArcBuilderPlugin
import java.time.Duration
import java.util.function.Consumer
import java.util.Locale
import java.util.UUID

class BuilderBookPreviewPresentationMockBukkitTest : FunSpec({
    test("owner controls stay available inside the ghost and preserve offered and pending quotes through the explicit menu") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val config = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).validated()
                val world = paper.addSimpleWorld("book-near-ghost")
                val player = paper.addPlayer("NearGhostOwner")
                player.teleport(org.bukkit.Location(world, 1.0, 64.0, -7.0))
                val site = previewSite(player, org.bukkit.Location(world, 0.0, 64.0, 0.0),
                    BuildBookData("house.schem", "Дом", playerCreated = true, blueprintId = UUID.randomUUID()))
                site.bookData.draft shouldBe true
                every { site.view } returns schematicTestSnapshot(listOf(
                    ArcSchematicBlock(ArcSchematicPoint(-4, 0, -3), "minecraft:stone", false, false),
                    ArcSchematicBlock(ArcSchematicPoint(5, 4, -3), "minecraft:stone", false, false)))
                val host = PreviewHost(site, BuilderBookPreviewConfirmation(BuilderBookPreviewConfirmationKind.DRAFT_ACTIVATION,
                    4, "Дом", Duration.ZERO, emptyList(), issuePriceMinor = 14_845), deferPreparation = true)
                previewPresentation(plugin, config, host, worldControlsEnabled = true).use { presentation ->
                    presentation.open(site)
                    presentation.retainConfirmation(site)
                    val offered = checkNotNull(presentation.worldFrame(player)).context
                    for (z in listOf(-4.0, -3.05, -2.5)) {
                        player.teleport(org.bukkit.Location(world, 1.0, 64.0, z))
                        val frame = checkNotNull(presentation.worldFrame(player))
                        frame.context shouldBe offered
                        val placement = frame.placement as ru.arc.paper.actionpanel.ActionPanelPlacement.FollowView
                        placement.settings.distance shouldBe 2.4
                        placement.motion shouldBe ru.arc.paper.actionpanel.ActionPanelViewMotion.AIM_STABLE
                        frame.options.depth shouldBe ru.arc.paper.actionpanel.ActionPanelDepth.VIEW_OVERLAY
                        frame.layout.buttons.size shouldBe 11
                        frame.layout.buttons.single { it.action == BuilderBookWorldAction.PRIMARY }.enabled shouldBe true
                        host.confirmCalls shouldBe 0
                    }
                    player.teleport(org.bukkit.Location(world, 1.0, 64.0, -7.0))
                    checkNotNull(presentation.worldFrame(player)).context shouldBe offered
                    player.teleport(org.bukkit.Location(world, 1.0, 64.0, -7.0, 180f, 0f))
                    presentation.worldFrame(player) shouldBe null
                    presentation.activateWorld(player, offered, BuilderBookWorldAction.PRIMARY)
                    host.confirmCalls shouldBe 0
                    player.teleport(org.bukkit.Location(world, 1.0, 64.0, -24.0))
                    presentation.worldFrame(player) shouldBe null
                    player.teleport(org.bukkit.Location(world, 1.0, 64.0, -19.0))
                    checkNotNull(presentation.worldFrame(player)).context shouldBe offered
                    player.teleport(org.bukkit.Location(world, 1.0, 64.0, -3.05))
                    presentation.openPlacementForOwner(player, site)
                    plain(player.openInventory.topInventory.getItem(25)!!.itemMeta.displayName()!!) shouldContain "148.45"
                    host.confirmCalls shouldBe 0
                    host.restoreCalls shouldBe 0
                    paper.callEvent(InventoryCloseEvent(player.openInventory))
                    player.closeInventory()
                    player.teleport(org.bukkit.Location(world, 1.0, 64.0, -7.0))
                    checkNotNull(presentation.worldFrame(player)).context shouldBe offered
                    host.currentConfirmation(player)?.issuePriceMinor shouldBe 14_845
                    host.restoreCalls shouldBe 0
                    host.confirmCalls shouldBe 0

                    presentation.clearConfirmation(player.uniqueId)
                    host.hasCurrentConfirmation = false
                    presentation.open(site)
                    presentation.activateWorld(player, checkNotNull(presentation.worldFrame(player)).context, BuilderBookWorldAction.PRIMARY)
                    val pending = checkNotNull(host.pendingPreparation)
                    val preparing = checkNotNull(presentation.worldFrame(player)).context
                    checkNotNull(preparing.preparation)
                    player.teleport(org.bukkit.Location(world, 1.0, 64.0, -3.05))
                    presentation.openPlacementForOwner(player, site)
                    paper.callEvent(InventoryCloseEvent(player.openInventory))
                    player.closeInventory()
                    player.teleport(org.bukkit.Location(world, 1.0, 64.0, -7.0))
                    checkNotNull(presentation.worldFrame(player)).context shouldBe preparing
                    host.hasCurrentConfirmation = true
                    pending(host.confirmation)
                    val quoted = checkNotNull(presentation.worldFrame(player))
                    quoted.context.preparation shouldBe null
                    quoted.context.confirmation?.issuePriceMinor shouldBe 14_845
                    val primary = quoted.layout.buttons.single { it.action == BuilderBookWorldAction.PRIMARY }
                    primary.enabled shouldBe true
                    plain(primary.text) shouldContain "148.45"
                    host.restoreCalls shouldBe 0
                    host.confirmCalls shouldBe 0
                }
            } finally { ConfigManager.clear() }
        }
    }

    test("Creative owner overlay stays in place through a down click and a pending transform") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val realPlugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val config = BuilderToolsConfig(ConfigManager.ofModule(realPlugin.dataPath, "builder-tools.yml")).validated()
                val world = mockk<org.bukkit.World>(relaxed = true)
                every { world.uid } returns UUID.randomUUID()
                every { world.minHeight } returns -64
                every { world.maxHeight } returns 320
                every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
                val solid = mockk<org.bukkit.block.Block> {
                    every { collisionShape.boundingBoxes } returns listOf(org.bukkit.util.BoundingBox(0.0, 0.0, 0.0, 1.0, 1.0, 1.0))
                }
                var collisionQueries = 0
                var rayQueries = 0
                every { world.getBlockAt(any<Int>(), any<Int>(), any<Int>()) } answers { collisionQueries++; solid }
                // A real solid wall is closer than every owner control; WORLD placement would refuse it.
                every { world.rayTraceBlocks(any<org.bukkit.Location>(), any<org.bukkit.util.Vector>(), any<Double>(),
                    any<org.bukkit.FluidCollisionMode>(), any<Boolean>(), any<java.util.function.Predicate<org.bukkit.block.Block>>()) } answers {
                    rayQueries++
                    if (thirdArg<Double>() < .45 || !lastArg<java.util.function.Predicate<org.bukkit.block.Block>>().test(solid)) null
                    else org.bukkit.util.RayTraceResult(
                        firstArg<org.bukkit.Location>().toVector().add(secondArg<org.bukkit.util.Vector>().clone().multiply(.45)))
                }
                every { world.spawn(any<org.bukkit.Location>(), eq(org.bukkit.entity.Interaction::class.java), any<Consumer<org.bukkit.entity.Interaction>>()) } answers {
                    var location = firstArg<org.bukkit.Location>().clone()
                    val interaction = mockk<org.bukkit.entity.Interaction>(relaxed = true)
                    every { interaction.uniqueId } returns UUID.randomUUID()
                    every { interaction.world } returns world
                    every { interaction.location } answers { location.clone() }
                    every { interaction.isValid } returns true
                    every { interaction.teleport(any<org.bukkit.Location>()) } answers { location = firstArg<org.bukkit.Location>().clone(); true }
                    thirdArg<Consumer<org.bukkit.entity.Interaction>>().accept(interaction)
                    interaction
                }
                val player = mockk<org.bukkit.entity.Player>(relaxed = true)
                val playerId = UUID.randomUUID()
                val feet = org.bukkit.Location(world, .5, 64.0, .5)
                var eye = feet.clone().add(0.0, 1.62, 0.0)
                every { player.uniqueId } returns playerId
                every { player.world } returns world
                every { player.isOnline } returns true
                every { player.isDead } returns false
                every { player.isChunkSent(any<Long>()) } returns true
                every { player.location } answers { feet.clone() }
                every { player.eyeLocation } answers { eye.clone() }
                every { player.gameMode } returns GameMode.CREATIVE
                every { player.openInventory.type } returns InventoryType.CREATIVE
                val server = mockk<org.bukkit.Server>(relaxed = true)
                every { server.onlinePlayers } returns listOf(player)
                every { server.getPlayer(playerId) } returns player
                val plugin = spyk(realPlugin)
                every { plugin.server } returns server
                val site = previewSite(player, org.bukkit.Location(world, .5, 64.0, 0.0), BuildBookData("house.schem", "Дом"))
                every { site.view } returns schematicTestSnapshot(listOf(
                    ArcSchematicBlock(ArcSchematicPoint(-4, 0, -3), "minecraft:stone", false, false),
                    ArcSchematicBlock(ArcSchematicPoint(5, 4, 4), "minecraft:stone", false, false)))
                val host = PreviewHost(site, BuilderBookPreviewConfirmation(BuilderBookPreviewConfirmationKind.CONSTRUCTION,
                    4, "Дом", Duration.ZERO, emptyList()), hasCurrentConfirmation = false)
                val packet = BuilderPlaqueDisplays()
                val tasks = QueuedBuilderPlanningTasks()
                previewPresentation(plugin, config, host, packet.owner, planningTasks = tasks, worldControlsEnabled = true).use { presentation ->
                    presentation.tick()
                    verify(exactly = 0) { server.onlinePlayers }
                    presentation.worldFrame(player) shouldBe null
                    verify(exactly = 0) { player.openInventory }
                    presentation.open(site)
                    val offered = checkNotNull(presentation.worldFrame(player))
                    offered.layout.buttons.size shouldBe 11
                    presentation.tick()
                    tasks.workerRuns shouldBe 0
                    packet.texts.size shouldBe 12 // Eleven actions and the title; no static instruction or height rows.
                    packet.texts.forEach { text -> verify {
                        text.display.isSeeThrough = true
                        text.display.isVisibleByDefault = false
                        text.display.showTo(playerId)
                    } }
                    collisionQueries shouldBe 0
                    rayQueries shouldBe 0
                    val downIndex = offered.layout.buttons.indexOfFirst { it.action == BuilderBookWorldAction.DOWN }
                    val initialLocations = packet.texts.map { it.location.clone() }
                    val aim = initialLocations[downIndex].clone().add(0.0, .1, 0.0)
                    eye = feet.clone().add(0.0, 1.62, 0.0).apply { direction = aim.toVector().subtract(toVector()) }
                    presentation.intercept(player) shouldBe true
                    host.adjustments shouldBe listOf(BuildBookPreviewAdjustment.Move(BuildBookPreviewMove.DOWN, fromWorldPanel = true))
                    presentation.intercept(player) shouldBe true
                    host.adjustments.size shouldBe 1 // Same-tick native/gesture duplicate belongs to Core's gate.
                    val movedOrigin = site.adjustedCenter.clone().subtract(0.0, 1.0, 0.0)
                    every { site.adjustedCenter } returns movedOrigin
                    every { site.transforming } returns true
                    presentation.tick()
                    val transforming = checkNotNull(presentation.worldFrame(player))
                    transforming.layout shouldBeSameInstanceAs offered.layout
                    transforming.inputEnabled shouldBe false
                    presentation.activateWorld(player, transforming.context, BuilderBookWorldAction.DOWN)
                    host.adjustments.size shouldBe 1
                    presentation.intercept(player) shouldBe true // Do not let the click fall through to the held book.
                    packet.texts.map { it.location } shouldBe initialLocations
                    every { site.transforming } returns false
                    presentation.refresh(site)
                    presentation.tick()
                    val settled = checkNotNull(presentation.worldFrame(player))
                    settled.layout shouldBeSameInstanceAs offered.layout
                    settled.inputEnabled shouldBe true
                    settled.context.origin.y shouldBe offered.context.origin.y - 1
                    packet.texts.map { it.location } shouldBe initialLocations
                    collisionQueries shouldBe 0
                    rayQueries shouldBe 0
                    eye = feet.clone().add(0.0, 1.62, 0.0).apply { yaw = 90f }
                    presentation.intercept(player) shouldBe false // A world click outside all controls stays unclaimed.
                    host.adjustments.size shouldBe 1
                    tasks.runComputations()
                    tasks.tick()
                    tasks.workerRuns shouldBe 1
                    tasks.runComputations()
                    tasks.tick()
                    tasks.workerRuns shouldBe 2
                    presentation.tick()
                    packet.texts.size shouldBe 14
                    checkNotNull(presentation.worldFrame(player)).context shouldBe settled.context
                    val old = checkNotNull(presentation.worldFrame(player)).context
                    every { site.rotation } returns 90
                    presentation.activateWorld(player, old, BuilderBookWorldAction.PRIMARY)
                    host.confirmCalls shouldBe 0
                }
            } finally { ConfigManager.clear() }
        }
    }

    test("arrows keep every step, settle in six world or four menu ticks, and publish by tick twelve") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            val config = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).validated()
            val world = paper.addSimpleWorld("book-moves")
            val owner = paper.addPlayer("RapidMoves")
            owner.teleport(world.getBlockAt(0, 64, -6).location)
            val book = BuildBookData("house.schem", "Дом")
            val building = schematicTestBuilding(book.buildingId)
            owner.inventory.setItemInMainHand(ItemStack(Material.BOOK).also { BuildBookCodec.write(it, book) })
            val renderer = mockk<BuilderDisplayRenderer>(relaxed = true)
            val host = mockk<BuilderBookPreviewPresentationHost>()
            every { host.currentWorldConfirmation(owner) } returns null
            every { host.currentConfirmation(owner) } returns null
            every { host.adjust(owner, any()) } answers {
                BuildingManager.adjustPendingPlacement(owner, secondArg(), System.currentTimeMillis())
            }
            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { scope ->
                previewPresentation(plugin, config, host, worldControlsEnabled = true, renderer = renderer).use { presentation ->
                    BuildingManager.installPreviewBridge(presentation, runSync = { it() }, moveTasks = scope)
                    try {
                        fun open() = BuildingManager.openPreview(owner, world.getBlockAt(0, 64, 0).location,
                            book, Long.MAX_VALUE, 16, building)
                        fun offered() = checkNotNull(presentation.worldFrame(owner)).context
                        val site = open()
                        val first = offered()
                        presentation.activateWorld(owner, first, BuilderBookWorldAction.UP)
                        paper.performTicks(5) // First possible repeat at 20 TPS after Core's duplicate window.
                        presentation.activateWorld(owner, first, BuilderBookWorldAction.UP)
                        site.centerBlock.blockY shouldBe 66
                        offered() shouldBe first
                        presentation.activateWorld(owner, first, BuilderBookWorldAction.PRIMARY)
                        verify(exactly = 0) { host.prepare(any(), any(), any()) }
                        paper.performTicks(5)
                        verify(exactly = 0) { renderer.refresh(any()) }
                        BuildingManager.hasExactOpenPreview(owner, book) shouldBe false
                        paper.performTicks(1)
                        offered().origin.y shouldBe 66
                        verify(exactly = 1) { renderer.refresh(site) }

                        repeat(3) {
                            if (it != 0) paper.performTicks(5)
                            presentation.activateWorld(owner, offered(), BuilderBookWorldAction.DOWN)
                        }
                        paper.performTicks(1)
                        verify(exactly = 1) { renderer.refresh(site) }
                        paper.performTicks(1)
                        offered().origin.y shouldBe 63
                        verify(exactly = 2) { renderer.refresh(site) }
                        presentation.activateWorld(owner, offered(), BuilderBookWorldAction.UP)
                        presentation.activateWorld(owner, offered(), BuilderBookWorldAction.ROTATE)
                        site.transforming shouldBe false
                        offered().origin.y shouldBe 64
                        verify(exactly = 3) { renderer.refresh(site) }

                        presentation.activateWorld(owner, offered(), BuilderBookWorldAction.UP)
                        val replacement = open()
                        paper.performTicks(6)
                        BuildingManager.pending(owner.uniqueId) shouldBeSameInstanceAs replacement
                        presentation.openPlacementForOwner(owner, replacement)
                        click(paper, owner, 11).isCancelled.shouldBeTrue()
                        paper.performTicks(3)
                        click(paper, owner, 11).isCancelled.shouldBeTrue()
                        replacement.centerBlock.blockY shouldBe 66
                        paper.performTicks(3)
                        verify(exactly = 0) { renderer.refresh(replacement) }
                        paper.performTicks(1)
                        verify(exactly = 1) { renderer.refresh(replacement) }
                        click(paper, owner, 29).isCancelled.shouldBeTrue()
                        owner.inventory.setItemInMainHand(ItemStack(Material.STONE))
                        paper.performTicks(4)
                        BuildingManager.pending(owner.uniqueId) shouldBe null
                        verify(exactly = 4) { renderer.refresh(any()) }
                    } finally {
                        BuildingManager.closePreview(owner.uniqueId)
                        BuildingManager.installPreviewBridge(null)
                        ConfigManager.clear()
                    }
                }
            }
        }
    }

    test("world controls reuse one layout per preview while checking live context, text and locale") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val config = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).validated()
                val messages = spyk(config.messages())
                BuilderLocalePolicy.configure("ru", followClientLocale = true)
                val owner = paper.addPlayer("BookLayout").also { it.setLocale(Locale.forLanguageTag("ru-RU")) }
                val book = BuildBookData("house.schem", "Дом")
                val site = previewSite(owner, owner.location.clone().add(0.0, 0.0, 7.0), book)
                val host = PreviewHost(site, BuilderBookPreviewConfirmation(BuilderBookPreviewConfirmationKind.CONSTRUCTION,
                    4, "Дом", Duration.ofMinutes(65), emptyList()))
                previewPresentation(plugin, config, host, worldControlsEnabled = true, messages = messages).use { presentation ->
                    fun frame() = checkNotNull(presentation.worldFrame(owner))
                    fun status() = plain(frame().layout.labels.single { it.key == "status" }.text)
                    presentation.open(site)
                    val first = frame()
                    repeat(20) { frame().layout shouldBeSameInstanceAs first.layout }
                    status() shouldBe "Кулдаун закончится через 1 ч 5 мин"
                    verify(exactly = 1) { messages.render("book.world-controls.title", any(), any()) }

                    host.confirmation = host.confirmation.copy(cooldownRemaining = Duration.ofMinutes(64).plusSeconds(1))
                    val updated = frame()
                    updated.layout shouldBeSameInstanceAs first.layout
                    updated.context.confirmation shouldBe host.confirmation
                    host.confirmation = host.confirmation.copy(cooldownRemaining = Duration.ofMinutes(64))
                    status() shouldBe "Кулдаун закончится через 1 ч 4 мин"
                    owner.setLocale(Locale.US)
                    status() shouldBe "Cooldown ends in 1 h 4 min"
                    host.confirmation = host.confirmation.copy(cooldownRemaining = Duration.ofMinutes(59).plusSeconds(1))
                    status() shouldBe "Cooldown ends in 1 h 0 min"
                    host.confirmation = host.confirmation.copy(cooldownRemaining = Duration.ofMillis(1))
                    status() shouldBe "Cooldown ends in 0 h 1 min"
                    every { site.bookData } returns book.copy(title = "Башня")
                    val renamed = frame()
                    plain(renamed.layout.labels.single { it.key == "title" }.text) shouldBe "Башня"

                    presentation.close(owner.uniqueId)
                    presentation.worldFrame(owner) shouldBe null
                    presentation.open(site)
                    val reopened = frame()
                    (reopened.layout === renamed.layout) shouldBe false
                    (reopened.context.session === renamed.context.session) shouldBe false
                }
            } finally {
                BuilderLocalePolicy.configure("ru", followClientLocale = false)
                ConfigManager.clear()
            }
        }
    }

    test("automatic world controls preserve all adjustments and require the exact offered draft price") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val config = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).validated()
                val world = paper.addSimpleWorld("world-book-controls")
                val owner = paper.addPlayer("WorldBookOwner")
                val inspector = paper.addPlayer("WorldBookInspector").also { it.addAttachment(plugin, BUILDER_PREVIEW_ADMIN_PERMISSION, true) }
                owner.teleport(world.getBlockAt(0, 64, -7).location)
                val site = previewSite(owner, world.getBlockAt(0, 64, 0).location, BuildBookData("house.schem", "Дом", playerCreated = true, blueprintId = UUID.randomUUID()))
                val host = PreviewHost(site, BuilderBookPreviewConfirmation(BuilderBookPreviewConfirmationKind.DRAFT_ACTIVATION,
                    4, "Дом", Duration.ZERO, emptyList(), issuePriceMinor = 14_845), hasCurrentConfirmation = false, deferConfirmation = true)
                val packet = BuilderPlaqueDisplays()
                previewPresentation(plugin, config, host, packet.owner, worldControlsEnabled = true, plaqueFollowPlayer = true).use { presentation ->
                    presentation.open(site)
                    val initial = checkNotNull(presentation.worldFrame(owner))
                    initial.layout.buttons.size shouldBe 11
                    presentation.worldFrame(inspector) shouldBe null
                    packet.audiencePredicates.single()(owner) shouldBe false
                    packet.audiencePredicates.single()(inspector) shouldBe true
                    val plain = PlainTextComponentSerializer.plainText()
                    plain.serialize(initial.layout.buttons.single { it.action == BuilderBookWorldAction.PRIMARY }.text) shouldBe
                        "Рассчитать цену\nбез оплаты"
                    for (action in listOf(BuilderBookWorldAction.LEFT, BuilderBookWorldAction.RIGHT, BuilderBookWorldAction.AWAY,
                        BuilderBookWorldAction.TOWARD, BuilderBookWorldAction.UP, BuilderBookWorldAction.DOWN,
                        BuilderBookWorldAction.ROTATE, BuilderBookWorldAction.MIRROR, BuilderBookWorldAction.RESET)) {
                        presentation.activateWorld(owner, checkNotNull(presentation.worldFrame(owner)).context, action)
                    }
                    host.adjustments shouldBe listOf(BuildBookPreviewMove.LEFT, BuildBookPreviewMove.RIGHT, BuildBookPreviewMove.AWAY,
                        BuildBookPreviewMove.TOWARD, BuildBookPreviewMove.UP, BuildBookPreviewMove.DOWN).map {
                        BuildBookPreviewAdjustment.Move(it, fromWorldPanel = true)
                    } +
                        listOf(BuildBookPreviewAdjustment.Rotate(90), BuildBookPreviewAdjustment.ToggleMirror, BuildBookPreviewAdjustment.Reset)
                    presentation.activateWorld(owner, initial.context, BuilderBookWorldAction.PRIMARY)
                    host.confirmCalls shouldBe 0
                    val priced = checkNotNull(presentation.worldFrame(owner))
                    plain.serialize(priced.layout.buttons.single { it.action == BuilderBookWorldAction.PRIMARY }.text) shouldContain "148.45💰"
                    host.confirmation = host.confirmation.copy(issuePriceMinor = 15_000)
                    presentation.activateWorld(owner, priced.context, BuilderBookWorldAction.PRIMARY)
                    host.confirmCalls shouldBe 0
                    val repriced = checkNotNull(presentation.worldFrame(owner))
                    plain.serialize(repriced.layout.buttons.single { it.action == BuilderBookWorldAction.PRIMARY }.text) shouldContain "150.00💰"
                    presentation.activateWorld(owner, repriced.context, BuilderBookWorldAction.PRIMARY)
                    host.confirmCalls shouldBe 1
                    val busy = checkNotNull(presentation.worldFrame(owner))
                    busy.layout.buttons.filter { it.enabled }.map { it.action } shouldBe listOf(BuilderBookWorldAction.CANCEL)
                    presentation.activateWorld(owner, repriced.context, BuilderBookWorldAction.PRIMARY)
                    host.confirmCalls shouldBe 1
                    presentation.activateWorld(owner, busy.context, BuilderBookWorldAction.CANCEL)
                    checkNotNull(host.pendingConfirmation).invoke(true)
                    host.completedConfirmations shouldBe emptyList()
                    presentation.open(site)
                    presentation.activateWorld(owner, repriced.context, BuilderBookWorldAction.PRIMARY)
                    host.confirmCalls shouldBe 1
                    presentation.openPlacementForTest(owner, site)
                    presentation.worldFrame(owner) shouldBe null
                    owner.closeInventory()
                    presentation.clearPlayer(owner.uniqueId)
                    presentation.worldFrame(owner) shouldBe null
                }
                previewPresentation(plugin, config, host).use { legacy ->
                    legacy.open(site)
                    legacy.worldFrame(owner) shouldBe null
                    legacy.intercept(owner) shouldBe false
                }
            } finally { ConfigManager.clear() }
        }
    }

    test("world preparation errors cooldown and changed transforms remain actionable without stale starts") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val config = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).validated()
                val owner = paper.addPlayer("WorldBookStates")
                val site = previewSite(owner, owner.location.clone().add(0.0, 0.0, 7.0), BuildBookData("house.schem", "Дом"))
                val host = PreviewHost(site, BuilderBookPreviewConfirmation(BuilderBookPreviewConfirmationKind.CONSTRUCTION,
                    4, "Дом", Duration.ofMinutes(5), emptyList()), deferPreparation = true, hasCurrentConfirmation = false)
                previewPresentation(plugin, config, host, worldControlsEnabled = true).use { presentation ->
                    presentation.open(site)
                    val first = checkNotNull(presentation.worldFrame(owner))
                    presentation.activateWorld(owner, first.context, BuilderBookWorldAction.PRIMARY)
                    checkNotNull(presentation.worldFrame(owner)).layout.buttons.count { it.enabled } shouldBe 1
                    checkNotNull(host.pendingPreparation).invoke(null)
                    val failed = checkNotNull(presentation.worldFrame(owner))
                    plain(failed.layout.labels.single { it.key == "status" }.text) shouldContain "Не удалось"
                    host.hasCurrentConfirmation = true
                    val cooldown = checkNotNull(presentation.worldFrame(owner))
                    cooldown.layout.buttons.single { it.action == BuilderBookWorldAction.PRIMARY }.enabled shouldBe false
                    cooldown.layout.buttons.single { it.action == BuilderBookWorldAction.ROTATE }.enabled shouldBe true
                    presentation.activateWorld(owner, cooldown.context, BuilderBookWorldAction.PRIMARY)
                    host.confirmCalls shouldBe 0
                    host.confirmation = host.confirmation.copy(cooldownRemaining = Duration.ZERO)
                    val ready = checkNotNull(presentation.worldFrame(owner))
                    every { site.rotation } returns 90
                    presentation.activateWorld(owner, ready.context, BuilderBookWorldAction.PRIMARY)
                    host.confirmCalls shouldBe 0
                    val rotated = checkNotNull(presentation.worldFrame(owner))
                    presentation.activateWorld(owner, rotated.context, BuilderBookWorldAction.PRIMARY)
                    host.confirmCalls shouldBe 1
                    host.completedConfirmations shouldBe listOf(BuilderBookPreviewConfirmationKind.CONSTRUCTION)
                }
            } finally { ConfigManager.clear() }
        }
    }

    test("plaque occupancy coalesces bursts and preserves one worker through cancellation and reopening") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val config = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).validated()
                val world = paper.addSimpleWorld("async-plaque")
                val player = paper.addPlayer("AsyncPlaqueOwner")
                player.teleport(world.getBlockAt(10, 64, 20).location)
                val site = previewSite(player, player.location, BuildBookData("house.schem", "Дом"))
                val mainThread = Thread.currentThread()
                var reads = 0
                val scanned = mutableListOf<Int>()
                fun snapshot(x: Int, fail: Boolean = false) = mockk<ArcSchematicSnapshot> {
                    every { blocks() } answers {
                        check(Thread.currentThread() !== mainThread)
                        reads++
                        scanned += x
                        if (fail) error("Obsolete schematic calculation failed")
                        listOf(ArcSchematicBlock(ArcSchematicPoint(x, 2, 0), "minecraft:birch_log", false, false))
                    }
                }
                var view = snapshot(-2)
                every { site.view } answers { view }
                val tasks = QueuedBuilderPlanningTasks()
                val packet = BuilderPlaqueDisplays()
                val host = PreviewHost(site, BuilderBookPreviewConfirmation(
                    BuilderBookPreviewConfirmationKind.CONSTRUCTION, 1, "Дом", Duration.ZERO, emptyList(),
                ))
                previewPresentation(plugin, config, host, packet.owner, unblockedPlaqueSpace(), tasks).use { presentation ->
                    presentation.retainConfirmation(site)
                    presentation.refresh(site)
                    packet.texts.size shouldBe 0
                    reads shouldBe 0
                    tasks.runComputations()
                    tasks.tick()
                    reads shouldBe 1
                    packet.texts.map { it.location.x }.distinct() shouldBe listOf(7.6)
                    presentation.refresh(site)
                    tasks.runComputations()
                    reads shouldBe 1

                    view = snapshot(-5)
                    presentation.refresh(site)
                    repeat(20) { index ->
                        view = snapshot(-6 - index)
                        presentation.refresh(site)
                    }
                    view = snapshot(-3)
                    presentation.refresh(site)
                    // The old, complete scene remains until the latest model is ready.
                    packet.texts.map { it.location.x }.distinct() shouldBe listOf(7.6)
                    tasks.runComputations()
                    scanned shouldBe listOf(-2, -5)
                    tasks.tick()
                    // Completing an obsolete pose starts only the newest queued source.
                    packet.texts.map { it.location.x }.distinct() shouldBe listOf(7.6)
                    tasks.runComputations()
                    tasks.tick()
                    scanned shouldBe listOf(-2, -5, -3)
                    packet.texts.size shouldBe 2
                    packet.texts.map { it.location.x }.distinct() shouldBe listOf(6.6)

                    view = snapshot(-8, fail = true)
                    presentation.refresh(site)
                    presentation.clearPlayer(player.uniqueId)
                    val reopened = previewSite(player, player.location, BuildBookData("house.schem", "Дом"))
                    var reopenedView = snapshot(-4)
                    every { reopened.view } answers { reopenedView }
                    presentation.retainConfirmation(reopened)
                    reopenedView = snapshot(-1)
                    presentation.refresh(reopened)
                    tasks.runComputations()
                    scanned shouldBe listOf(-2, -5, -3, -8)
                    tasks.tick()
                    // Closing cannot free the old worker's slot or let its failure remove the new preview.
                    packet.texts.size shouldBe 2
                    packet.texts.forEach { io.mockk.verify(exactly = 1) { it.display.remove() } }
                    tasks.runComputations()
                    tasks.tick()
                    scanned shouldBe listOf(-2, -5, -3, -8, -1)
                    packet.texts.size shouldBe 4
                    packet.texts.takeLast(2).map { it.location.x }.distinct() shouldBe listOf(8.6)

                    reopenedView = snapshot(-9)
                    presentation.refresh(reopened)
                    reopenedView = snapshot(-10)
                    presentation.refresh(reopened)
                    presentation.close()
                    tasks.runComputations()
                    tasks.tick()
                    tasks.runComputations()
                    scanned shouldBe listOf(-2, -5, -3, -8, -1, -9)
                    packet.texts.size shouldBe 4
                    packet.texts.forEach { io.mockk.verify(exactly = 1) { it.display.remove() } }
                }
            } finally { ConfigManager.clear() }
        }
    }

    test("fixed plan retains a clickable world hologram until confirmation cleanup") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val config = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).validated()
                val world = paper.addSimpleWorld("fixed-plan-plaque")
                val player = paper.addPlayer("FixedPlanOwner").also { it.setLocale(Locale.forLanguageTag("ru-RU")) }
                player.teleport(world.getBlockAt(10, 64, 20).location)
                val site = previewSite(player, player.location, BuildBookData("house.schem", "Дом"))
                every { site.view } returns schematicTestSnapshot(listOf(
                    ArcSchematicBlock(ArcSchematicPoint(-2, 2, 0), "minecraft:birch_log", false, false),
                    ArcSchematicBlock(ArcSchematicPoint(3, 2, 5), "minecraft:birch_log", false, false),
                    ArcSchematicBlock(ArcSchematicPoint(-6, 0, -3), "minecraft:dirt_path", false, false),
                    ArcSchematicBlock(ArcSchematicPoint(-5, 8, 0), "minecraft:birch_stairs", false, false),
                ))
                val panelWorld = mockk<org.bukkit.World>(relaxed = true)
                every { panelWorld.uid } returns world.uid
                every { panelWorld.minHeight } returns -64
                every { panelWorld.maxHeight } returns 320
                every { panelWorld.isChunkLoaded(any<Int>(), any<Int>()) } returns true
                val packet = BuilderPlaqueDisplays()
                val panels = mutableListOf<org.bukkit.entity.Interaction>()
                every { panelWorld.spawn(any<org.bukkit.Location>(), org.bukkit.entity.Interaction::class.java, any<java.util.function.Consumer<org.bukkit.entity.Interaction>>()) } answers {
                    var targetLocation = firstArg<org.bukkit.Location>().clone()
                    var width = 0f
                    var height = 0f
                    mockk<org.bukkit.entity.Interaction>(relaxed = true).also { panel ->
                        every { panel.uniqueId } returns UUID.randomUUID()
                        every { panel.isValid } returns true
                        every { panel.location } answers { targetLocation.clone() }
                        every { panel.teleport(any<org.bukkit.Location>()) } answers { targetLocation = firstArg(); true }
                        every { panel.interactionWidth } answers { width }
                        every { panel.interactionWidth = any() } answers { width = firstArg() }
                        every { panel.interactionHeight } answers { height }
                        every { panel.interactionHeight = any() } answers { height = firstArg() }
                        thirdArg<Consumer<org.bukkit.entity.Interaction>>().accept(panel)
                        panels += panel
                    }
                }
                every { site.world } returns panelWorld
                every { site.adjustedCenter } returns player.location
                val host = PreviewHost(site, BuilderBookPreviewConfirmation(
                    kind = BuilderBookPreviewConfirmationKind.CONSTRUCTION,
                    blockCount = 1, title = "Дом", cooldownRemaining = Duration.ZERO,
                    requiredMaterials = emptyList(),
                ))
                previewPresentation(plugin, config, host, packet.owner, unblockedPlaqueSpace()).use { presentation ->
                    presentation.close(player.uniqueId)
                    presentation.retainConfirmation(site)
                    presentation.captureMockedPlaqueControls()
                    packet.texts.size shouldBe 2
                    // The preview's birch columns are packet-only, extending west of the book origin.
                    // Their minimum world X is 8; both faces must start outside that full block volume.
                    packet.texts.map { it.location.x }.distinct() shouldBe listOf(7.6)
                    packet.texts.forEach { record ->
                        io.mockk.verify(exactly = 1) { record.display.displayWidth = 3f }
                        io.mockk.verify(exactly = 1) { record.display.displayHeight = 1.5f }
                    }
                    panels.size shouldBe 4
                    panels.forEach { panel ->
                        panel.interactionWidth shouldBe 2.35f
                        (panel.interactionHeight > 1.5f) shouldBe true
                    }
                    presentation.refresh(site)
                    presentation.captureMockedPlaqueControls()
                    packet.texts.size shouldBe 2
                    io.mockk.verify(exactly = 4) {
                        panelWorld.spawn(any<org.bukkit.Location>(), org.bukkit.entity.Interaction::class.java, any<Consumer<org.bukkit.entity.Interaction>>())
                    }
                    val admin = mockk<org.bukkit.entity.Player> {
                        every { uniqueId } returns UUID.randomUUID()
                        every { hasPermission(BUILDER_PREVIEW_ADMIN_PERMISSION) } returns true
                    }
                    val stranger = mockk<org.bukkit.entity.Player> {
                        every { uniqueId } returns UUID.randomUUID()
                        every { hasPermission(BUILDER_PREVIEW_ADMIN_PERMISSION) } returns false
                    }
                    packet.audiencePredicates.single()(player) shouldBe true
                    packet.audiencePredicates.single()(admin) shouldBe true
                    packet.audiencePredicates.single()(stranger) shouldBe false
                    val updatedBackground = Color.fromARGB(100, 10, 30, 50)
                    presentation.updatePlaqueAppearance(config.plaqueAppearance().copy(background = updatedBackground,
                        trail = config.plaqueAppearance().trail.copy(enabled = false))) shouldBe 1
                    presentation.captureMockedPlaqueControls()
                    packet.texts.size shouldBe 2
                    panels.size shouldBe 4
                    packet.texts.forEach { record ->
                        io.mockk.verify { record.display.backgroundColor = updatedBackground }
                        io.mockk.verify(exactly = 0) { record.display.remove() }
                    }
                    panels.forEach { panel -> io.mockk.verify(exactly = 0) { panel.remove() } }
                    val glowing = config.plaqueAppearance().copy(glowEnabled = true)
                    presentation.updatePlaqueAppearance(glowing) shouldBe 1
                    presentation.captureMockedPlaqueControls()
                    packet.blocks.size shouldBe 4
                    packet.blocks.forEach { block ->
                        io.mockk.verify { block.isGlowing = true }
                        io.mockk.verify { block.glowColorOverride = glowing.glowColor }
                    }
                    presentation.updatePlaqueAppearance(glowing.copy(glowColor = Color.ORANGE)) shouldBe 1
                    presentation.captureMockedPlaqueControls()
                    packet.blocks.size shouldBe 4
                    presentation.updatePlaqueAppearance(glowing.copy(glowEnabled = false)) shouldBe 1
                    presentation.captureMockedPlaqueControls()
                    packet.blocks.forEach { block -> io.mockk.verify(exactly = 1) { block.remove() } }
                    packet.texts.size shouldBe 2
                    panels.size shouldBe 4
                    presentation.openCurrentPlacement(player, null) shouldBe true
                    val chatMenu = player.openInventory.topInventory
                    val event = org.bukkit.event.player.PlayerInteractEntityEvent(
                        player, panels.first(), org.bukkit.inventory.EquipmentSlot.HAND,
                    )
                    paper.callEvent(event)
                    event.isCancelled.shouldBeTrue()
                    (player.openInventory.topInventory === chatMenu) shouldBe true
                    player.openInventory.topInventory.getItem(25)?.type shouldBe Material.LIME_CONCRETE
                    plain(player.openInventory.topInventory.getItem(25)!!.itemMeta.displayName()!!) shouldContain "Подтвердить строительство"
                    presentation.clearConfirmation(player.uniqueId)
                    panels.forEach { panel -> io.mockk.verify(exactly = 1) { panel.remove() } }
                    packet.texts.forEach { record -> io.mockk.verify(exactly = 1) { record.display.remove() } }
                    io.mockk.verify(exactly = 0) {
                        panelWorld.spawn(any<org.bukkit.Location>(), org.bukkit.entity.TextDisplay::class.java, any<Consumer<org.bukkit.entity.TextDisplay>>())
                    }
                    host.restoreCalls shouldBe 0
                    presentation.openCurrentPlacement(player, null) shouldBe false
                }
            } finally { ConfigManager.clear() }
        }
    }

    test("permitted admin opens a read-only foreign preview status") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val config = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).validated()
                val world = paper.addSimpleWorld("book-preview-inspection")
                val owner = paper.addPlayer("HouseOwner").also { it.gameMode = GameMode.CREATIVE }
                val admin = paper.addPlayer("PreviewAdmin").also {
                    it.gameMode = GameMode.CREATIVE
                    it.setLocale(Locale.forLanguageTag("ru-RU"))
                }
                val book = BuildBookData(
                    buildingId = "house.schem",
                    title = "Дом",
                    playerCreated = true,
                    creatorId = owner.uniqueId,
                    creatorName = owner.name,
                    blueprintId = UUID.randomUUID(),
                    contentSha256 = "a".repeat(64),
                    schematicSha256 = "b".repeat(64),
                ).validated()
                val site = previewSite(owner, world.getBlockAt(10, 64, 20).location, book)
                val host = PreviewHost(
                    site,
                    BuilderBookPreviewConfirmation(
                        kind = BuilderBookPreviewConfirmationKind.DRAFT_ACTIVATION,
                        blockCount = 401,
                        title = "Дом",
                        cooldownRemaining = Duration.ZERO,
                        requiredMaterials = emptyList(),
                    ),
                )

                previewPresentation(plugin, config, host).use { presentation ->
                    presentation.openInspectionForTest(admin, site)

                    val inventory = admin.openInventory.topInventory
                    inventory.size shouldBe 27
                    plain(inventory.getItem(13)!!.itemMeta.displayName()!!) shouldContain "Контур дома"
                    plainLore(inventory.getItem(13)!!) shouldContain "HouseOwner"
                    host.adjustments shouldBe emptyList()
                    host.confirmCalls shouldBe 0
                }
            } finally {
                ConfigManager.clear()
            }
        }
    }

    test("closing build confirmation restores the world hologram and placement stage") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val config = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).validated()
                val world = paper.addSimpleWorld("book-preview-close")
                val player = paper.addPlayer("PreviewCloser").also {
                    it.gameMode = GameMode.CREATIVE
                    it.setLocale(Locale.forLanguageTag("ru-RU"))
                }
                val site = previewSite(player, world.getBlockAt(10, 64, 20).location, BuildBookData("house.schem", "Дом"))
                val host = PreviewHost(
                    site,
                    BuilderBookPreviewConfirmation(
                        kind = BuilderBookPreviewConfirmationKind.CONSTRUCTION,
                        blockCount = 1,
                        title = "Дом",
                        cooldownRemaining = Duration.ZERO,
                        requiredMaterials = emptyList(),
                    ),
                    deferPreparation = true,
                    hasCurrentConfirmation = false,
                    deferConfirmation = true,
                )

                previewPresentation(plugin, config, host).use { presentation ->
                    presentation.openPlacementForTest(player, site)
                    click(paper, player, 25).isCancelled.shouldBeTrue()
                    val staleCompletion = checkNotNull(host.pendingPreparation)
                    paper.callEvent(InventoryCloseEvent(player.openInventory))

                    host.restoreCalls shouldBe 1

                    presentation.openPlacementForTest(player, site)
                    click(paper, player, 25).isCancelled.shouldBeTrue()
                    host.hasCurrentConfirmation = true
                    staleCompletion(host.confirmation)
                    host.confirmCalls shouldBe 0
                    checkNotNull(host.pendingPreparation)(host.confirmation)
                    host.confirmCalls shouldBe 1

                    presentation.openPlacementForTest(player, site)
                    val reopened = player.openInventory.topInventory
                    reopened.getItem(25)?.type shouldBe Material.LIME_CONCRETE
                    plain(reopened.getItem(25)!!.itemMeta.displayName()!!) shouldContain "Подтвердить строительство"
                    host.restoreCalls shouldBe 1
                }
            } finally {
                ConfigManager.clear()
            }
        }
    }

    test("placement menu moves only the preview session and confirms from the same hologram menu") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val moduleConfig = ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")
                val config = BuilderToolsConfig(moduleConfig).validated()
                moduleConfig.setInt(
                    "paper-menus.preview.layouts.book-preview-placement.elements.left.slot",
                    18,
                )
                BuilderToolsConfiguration.install(
                    BuilderToolsConfiguration.current(plugin.dataPath).copy(builder = moduleConfig, settings = config),
                )
                val world = paper.addSimpleWorld("book-preview-menu")
                val player = paper.addPlayer("PreviewOwner").also {
                    it.gameMode = GameMode.CREATIVE
                    it.setLocale(Locale.forLanguageTag("ru-RU"))
                }
                val book = BuildBookData("house.schem", "Дом")
                val site = mockk<ConstructionSite>()
                every { site.transforming } returns false
                val snapshot = mockk<ConstructionSiteSnapshot>()
                every { site.player } returns player
                every { site.bookData } returns book
                every { site.centerBlock } returns world.getBlockAt(10, 64, 20).location
                every { site.rotation } returns 180
                every { site.snapshot() } returns snapshot
                val plan = plan(player.uniqueId, world.uid)
                val requiredMaterial = item(Material.OAK_PLANKS, 32)
                val host = PreviewHost(
                    site,
                    BuilderBookPreviewConfirmation(
                        kind = BuilderBookPreviewConfirmationKind.CONSTRUCTION,
                        blockCount = plan.changes.size,
                        title = "Дом",
                        cooldownRemaining = Duration.ofHours(7),
                        requiredMaterials = listOf(requiredMaterial),
                    ),
                )
                val renderer = mockk<BuilderDisplayRenderer>(relaxed = true)

                BuilderBookPreviewPresentation(
                    plugin = plugin,
                    renderer = renderer,
                    messages = config.messages(),
                    host = host,
                    panelHeightOffset = 2.25,
                    panelFrontOffset = 0.4,
                    panelInteractionWidth = 3f,
                    panelInteractionHeight = 1.5f,
                    panelLineWidth = 180,
                    panelBackgroundColor = Color.fromARGB(0xB2, 0x1C, 0x23, 0x28),
                    panelGlowColor = Color.fromRGB(0xFF, 0xB1, 0x42),
                    viewRange = 64.0,
                    displays = mockk(relaxed = true),
                    planningTasks = ImmediateBuilderPlanningTasks,
                ).use { presentation ->
                    presentation.openPlacementForTest(player, site)
                    val placement = player.openInventory.topInventory

                    placement.size shouldBe 45
                    placement.getItem(18)?.type shouldBe Material.ARROW
                    placement.getItem(19)?.type shouldBe Material.GRAY_STAINED_GLASS_PANE
                    plain(placement.getItem(18)!!.itemMeta.displayName()!!) shouldContain "Влево"
                    click(paper, player, 18).isCancelled.shouldBeTrue()
                    host.adjustments shouldBe listOf(BuildBookPreviewAdjustment.Move(BuildBookPreviewMove.LEFT))

                    placement.getItem(20)?.type shouldBe Material.COMPASS
                    click(paper, player, 20).isCancelled.shouldBeTrue()
                    host.adjustments.last() shouldBe BuildBookPreviewAdjustment.Rotate(90)

                    click(paper, player, 37).isCancelled.shouldBeTrue()
                    host.adjustments.last() shouldBe BuildBookPreviewAdjustment.ToggleMirror

                    every { site.transforming } returns true
                    repeat(3) { click(paper, player, 25).isCancelled.shouldBeTrue() }
                    player.nextComponentMessage() shouldBe null
                    host.confirmCalls shouldBe 0
                    io.mockk.verify(exactly = 0) { site.snapshot() }
                    every { site.transforming } returns false
                    every { renderer.bookPlacementPending(site) } returns true
                    click(paper, player, 25).isCancelled.shouldBeTrue()
                    io.mockk.verify(exactly = 0) { site.snapshot() }
                    host.confirmCalls shouldBe 0
                    every { renderer.bookPlacementPending(site) } returns false

                    click(paper, player, 25).isCancelled.shouldBeTrue()
                    plain(checkNotNull(player.nextComponentMessage())) shouldContain "7 ч 0 мин"
                    // The prepared plan no longer owns a preview scene. Its retained snapshot can be retried.
                    every { renderer.bookPlacementPending(site) } returns true
                    for ((duration, expected) in listOf(
                        Duration.ofMinutes(59).plusSeconds(1) to "1 ч 0 мин",
                        Duration.ofMinutes(1).plusMillis(1) to "0 ч 2 мин",
                        Duration.ofMinutes(1) to "0 ч 1 мин",
                        Duration.ofMillis(1) to "0 ч 1 мин",
                    )) {
                        host.confirmation = host.confirmation.copy(cooldownRemaining = duration)
                        click(paper, player, 25).isCancelled.shouldBeTrue()
                        plain(checkNotNull(player.nextComponentMessage())) shouldContain expected
                    }
                    every { renderer.bookPlacementPending(site) } returns false
                    paper.performTicks(1)
                    val stillPlacement = player.openInventory.topInventory
                    (stillPlacement === placement) shouldBe true
                    stillPlacement.size shouldBe 45
                    stillPlacement.getItem(21)?.type shouldBe Material.ARROW
                    stillPlacement.getItem(25)?.type shouldBe Material.LIME_CONCRETE
                    plain(stillPlacement.getItem(25)!!.itemMeta.displayName()!!) shouldContain "Подтвердить строительство"
                    host.confirmCalls shouldBe 0
                    // Even after conversion to a prepared plan, the same menu
                    // must restore editable placement before moving it again.
                    click(paper, player, 18).isCancelled.shouldBeTrue()
                    host.restoreCalls shouldBe 1
                    host.adjustments.last() shouldBe BuildBookPreviewAdjustment.Move(BuildBookPreviewMove.LEFT)

                    host.confirmation = host.confirmation.copy(
                        cooldownRemaining = Duration.ZERO,
                        requiredMaterials = emptyList(),
                    )
                    click(paper, player, 25).isCancelled.shouldBeTrue()
                    host.confirmCalls shouldBe 1
                    host.completedConfirmations shouldBe listOf(BuilderBookPreviewConfirmationKind.CONSTRUCTION)
                }
            } finally {
                ConfigManager.clear()
            }
        }
    }

    test("draft activation stays in the preview gui and uses its green button to mint") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val config = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).validated()
                val world = paper.addSimpleWorld("draft-preview-menu")
                val player = paper.addPlayer("DraftOwner").also {
                    it.gameMode = GameMode.CREATIVE
                    it.setLocale(Locale.forLanguageTag("ru-RU"))
                }
                val book = BuildBookData(
                    buildingId = "house.schem",
                    title = "Дом",
                    playerCreated = true,
                    creatorId = player.uniqueId,
                    creatorName = player.name,
                    blueprintId = UUID.randomUUID(),
                    contentSha256 = "a".repeat(64),
                    schematicSha256 = "b".repeat(64),
                    blockCount = 401,
                ).validated()
                val site = mockk<ConstructionSite>()
                every { site.transforming } returns false
                val snapshot = mockk<ConstructionSiteSnapshot>()
                every { site.player } returns player
                every { site.bookData } returns book
                every { site.centerBlock } returns world.getBlockAt(10, 64, 20).location
                every { site.rotation } returns 0
                every { site.snapshot() } returns snapshot
                val host = PreviewHost(
                    site,
                    BuilderBookPreviewConfirmation(
                        kind = BuilderBookPreviewConfirmationKind.DRAFT_ACTIVATION,
                        blockCount = 401,
                        title = "Дом",
                        cooldownRemaining = Duration.ZERO,
                        requiredMaterials = emptyList(),
                        materialCostMinor = 12_345,
                        constructionFeeMinor = 2_500,
                        issuePriceMinor = 14_845,
                    ),
                    hasCurrentConfirmation = false,
                    deferConfirmation = true,
                )

                BuilderBookPreviewPresentation(
                    plugin = plugin,
                    renderer = mockk(relaxed = true),
                    messages = config.messages(),
                    host = host,
                    panelHeightOffset = 2.25,
                    panelFrontOffset = 0.4,
                    panelInteractionWidth = 3f,
                    panelInteractionHeight = 1.5f,
                    panelLineWidth = 180,
                    panelBackgroundColor = Color.fromARGB(0xB2, 0x1C, 0x23, 0x28),
                    panelGlowColor = Color.fromRGB(0xFF, 0xB1, 0x42),
                    viewRange = 64.0,
                    displays = mockk(relaxed = true),
                    planningTasks = ImmediateBuilderPlanningTasks,
                ).use { presentation ->
                    presentation.openPlacementForTest(player, site)
                    val originalMenu = player.openInventory.topInventory
                    plain(originalMenu.getItem(25)!!.itemMeta.displayName()!!) shouldContain "Рассчитать активацию"
                    click(paper, player, 25).isCancelled.shouldBeTrue()
                    host.confirmCalls shouldBe 0
                    paper.performTicks(1)
                    (player.openInventory.topInventory === originalMenu) shouldBe true
                    plain(player.openInventory.topInventory.getItem(25)!!.itemMeta.displayName()!!) shouldContain
                        "148.45"
                    host.confirmation = host.confirmation.copy(issuePriceMinor = 15_000)
                    click(paper, player, 25).isCancelled.shouldBeTrue()
                    host.confirmCalls shouldBe 0
                    paper.performTicks(1)
                    plain(player.openInventory.topInventory.getItem(25)!!.itemMeta.displayName()!!) shouldContain "150.00"
                    click(paper, player, 25).isCancelled.shouldBeTrue()
                    host.confirmCalls shouldBe 1
                    host.completedConfirmations shouldBe emptyList()
                    (player.openInventory.topInventory === originalMenu) shouldBe true
                    click(paper, player, 25).isCancelled.shouldBeTrue()
                    host.confirmCalls shouldBe 1
                    checkNotNull(host.pendingConfirmation).invoke(true)
                    host.completedConfirmations shouldBe listOf(BuilderBookPreviewConfirmationKind.DRAFT_ACTIVATION)
                }
            } finally {
                ConfigManager.clear()
            }
        }
    }

    test("system-book selector marks the current choice and forwards selection without confirming construction") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(paper.createSimplePlugin("ArcCoreVisualFixture"))
            BuilderToolsModule.shutdown()
            try {
                val config = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).validated()
                val player = paper.addPlayer("SelectorOwner").also {
                    it.gameMode = GameMode.CREATIVE
                    it.setLocale(Locale.forLanguageTag("ru-RU"))
                }
                val choices = listOf("birch.schem", "oak.schem", "spruce.schem", "stone.schem").mapIndexed { index, id ->
                    SystemBuildBookDefinition(
                        buildingId = id,
                        title = "Дом ${index + 1}",
                        playerEnabled = true,
                        materialsIncluded = false,
                    ).validated()
                }
                val book = BuildBookData(
                    buildingId = "spruce.schem",
                    title = "Дом 3",
                    selectableBuildingIds = choices.map(SystemBuildBookDefinition::buildingId),
                ).validated()
                val site = mockk<ConstructionSite>(relaxed = true)
                val host = PreviewHost(
                    site,
                    BuilderBookPreviewConfirmation(
                        kind = BuilderBookPreviewConfirmationKind.CONSTRUCTION,
                        blockCount = 1,
                        title = book.title,
                        cooldownRemaining = Duration.ZERO,
                        requiredMaterials = emptyList(),
                    ),
                )
                val selected = mutableListOf<String>()

                previewPresentation(plugin, config, host).use { presentation ->
                    presentation.openSelector(player, book, choices, selected::add) { error("selector edit should not be called") }

                    val selector = player.openInventory.topInventory
                    selector.size shouldBe 36
                    selector.getItem(10)?.type shouldBe Material.OAK_DOOR
                    selector.getItem(12)?.type shouldBe Material.OAK_DOOR
                    selector.getItem(14)?.type shouldBe Material.LIME_DYE
                    selector.getItem(16)?.type shouldBe Material.OAK_DOOR

                    click(paper, player, 16).isCancelled.shouldBeTrue()
                    selected shouldBe listOf("stone.schem")
                    host.confirmCalls shouldBe 0
                }
            } finally {
                ConfigManager.clear()
            }
        }
    }
})

private fun item(material: Material, amount: Int): BuilderItemAmount = BuilderItemAmount(
    BuilderItemCodec.encodePrototype(ItemStack(material)),
    material.key.toString(),
    amount,
)

private class PreviewHost(
    private val site: ConstructionSite,
    var confirmation: BuilderBookPreviewConfirmation,
    private val deferPreparation: Boolean = false,
    var hasCurrentConfirmation: Boolean = true,
    var deferConfirmation: Boolean = false,
) : BuilderBookPreviewPresentationHost {
    val adjustments = mutableListOf<BuildBookPreviewAdjustment>()
    var confirmCalls = 0
    var restoreCalls = 0
    val completedConfirmations = mutableListOf<BuilderBookPreviewConfirmationKind>()
    var pendingPreparation: ((BuilderBookPreviewConfirmation?) -> Unit)? = null
    var pendingConfirmation: ((Boolean) -> Unit)? = null

    override fun adjust(player: org.bukkit.entity.Player, adjustment: BuildBookPreviewAdjustment): ConstructionSite {
        adjustments += adjustment
        return site
    }

    override fun prepare(
        player: org.bukkit.entity.Player,
        site: ConstructionSite,
        complete: (BuilderBookPreviewConfirmation?) -> Unit,
    ) {
        if (deferPreparation) pendingPreparation = complete else {
            hasCurrentConfirmation = true
            complete(confirmation)
        }
    }

    override fun currentConfirmation(player: org.bukkit.entity.Player): BuilderBookPreviewConfirmation? =
        confirmation.takeIf { hasCurrentConfirmation }

    override fun confirm(player: org.bukkit.entity.Player, complete: (Boolean) -> Unit) {
        confirmCalls += 1
        if (deferConfirmation) pendingConfirmation = complete else complete(true)
    }

    override fun complete(player: org.bukkit.entity.Player, kind: BuilderBookPreviewConfirmationKind) {
        completedConfirmations += kind
    }

    override fun restore(player: org.bukkit.entity.Player, snapshot: ConstructionSiteSnapshot): ConstructionSite {
        restoreCalls += 1
        hasCurrentConfirmation = false
        return site
    }

    override fun cancel(player: org.bukkit.entity.Player) = Unit
}

private fun previewSite(
    player: org.bukkit.entity.Player,
    location: org.bukkit.Location,
    book: BuildBookData,
): ConstructionSite {
    val site = mockk<ConstructionSite>()
                every { site.transforming } returns false
    val snapshot = mockk<ConstructionSiteSnapshot>()
    every { site.player } returns player
    every { site.world } returns location.world!!
    every { site.adjustedCenter } returns location
    every { site.view } returns schematicTestSnapshot(listOf(
        ArcSchematicBlock(ArcSchematicPoint(0, 2, 0), "minecraft:birch_log", false, false),
    ))
    every { site.corners } returns ConstructionSite.Corners(BlockVector3.ZERO, BlockVector3.ZERO)
    every { site.worldLocation(any()) } answers {
        val relative = firstArg<BlockVector3>()
        location.clone().add(relative.x().toDouble(), relative.y().toDouble(), relative.z().toDouble())
    }
    every { site.bookData } returns book
    every { site.centerBlock } returns location
    every { site.rotation } returns 0
    every { site.mirrored } returns false
    every { site.expiresAtMillis } returns System.currentTimeMillis() + 180_000L
    every { site.snapshot() } returns snapshot
    return site
}

private fun previewPresentation(
    plugin: ArcBuilderPlugin,
    config: BuilderToolsConfig,
    host: BuilderBookPreviewPresentationHost,
    displays: PaperPacketDisplays = mockk(relaxed = true),
    space: PaperSpatialSpace = unblockedPlaqueSpace(),
    planningTasks: BuilderPlanningTasks = ImmediateBuilderPlanningTasks,
    worldControlsEnabled: Boolean = false,
    plaqueFollowPlayer: Boolean = false,
    messages: LocalizedMiniMessage = config.messages(),
    renderer: BuilderDisplayRenderer = mockk(relaxed = true),
): BuilderBookPreviewPresentation = BuilderBookPreviewPresentation(
    plugin = plugin,
    renderer = renderer,
    messages = messages,
    host = host,
    panelHeightOffset = 2.25,
    panelFrontOffset = 0.4,
    panelInteractionWidth = 3f,
    panelInteractionHeight = 1.5f,
    panelLineWidth = 180,
    panelBackgroundColor = Color.fromARGB(0xB2, 0x1C, 0x23, 0x28),
    panelGlowColor = Color.fromRGB(0xFF, 0xB1, 0x42),
    viewRange = 64.0,
    displays = displays,
    space = space,
    planningTasks = planningTasks,
    worldControlsEnabled = worldControlsEnabled,
    plaqueFollowPlayer = plaqueFollowPlayer,
)

/** The mocked display owner has no tick; drive its Core participant's native capture explicitly. */
private fun BuilderBookPreviewPresentation.captureMockedPlaqueControls() {
    val controls = javaClass.getDeclaredField("controls").apply { isAccessible = true }.get(this)
    val participant = controls.javaClass.getDeclaredField("participant").apply { isAccessible = true }.get(controls)
    val capture = participant.javaClass.getMethod("captureSteps", List::class.java).apply { isAccessible = true }
    val steps = capture.invoke(participant, emptyList<Any>()) as Iterator<*>
    while (steps.hasNext()) steps.next()
}

private fun plan(playerId: UUID, worldId: UUID): BuilderPlan {
    val now = 1_800_000_000_000L
    val change = BuilderBlockChange(
        BuilderBlockPos(worldId, 10, 64, 20),
        "minecraft:air",
        "minecraft:stone",
    )
    val item = BuilderItemAmount(
        BuilderItemCodec.encodePrototype(ItemStack(Material.STONE)),
        Material.STONE.key.toString(),
        12,
    )
    return BuilderPlan(
        id = UUID.randomUUID(),
        playerId = playerId,
        kind = BuilderPlanKind.BUILD_BOOK,
        changes = listOf(change),
        costs = listOf(item),
        rewards = emptyList(),
        createdAtMillis = now,
        expiresAtMillis = now + 60_000,
    ).validated()
}

private fun click(
    paper: MockBukkitTestRuntime,
    player: org.bukkit.entity.Player,
    rawSlot: Int,
): InventoryClickEvent = paper.callEvent(
    InventoryClickEvent(
        player.openInventory,
        InventoryType.SlotType.CONTAINER,
        rawSlot,
        ClickType.LEFT,
        InventoryAction.PICKUP_ALL,
    ),
)

private fun plain(component: net.kyori.adventure.text.Component): String =
    PlainTextComponentSerializer.plainText().serialize(component)

private fun plainLore(item: ItemStack): String = item.itemMeta.lore().orEmpty().joinToString("\n", transform = ::plain)
