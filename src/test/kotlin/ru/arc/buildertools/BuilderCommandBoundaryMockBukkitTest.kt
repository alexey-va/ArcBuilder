package ru.arc.buildertools

import com.destroystokyo.paper.event.brigadier.AsyncPlayerSendSuggestionsEvent
import com.mojang.brigadier.suggestion.SuggestionsBuilder
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.command.Command
import org.bukkit.command.CommandException
import org.bukkit.command.CommandSender
import org.bukkit.command.PluginCommandUtils
import org.bukkit.entity.Player
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import ru.arc.autobuild.ConstructionSite
import ru.arc.autobuild.BuildBookData
import ru.arc.autobuild.BuildBookItems
import ru.arc.autobuild.PlayerBuildBookDigestInspection
import ru.arc.config.ConfigManager
import ru.arc.observability.RuntimeHealthState
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.loadPlugin
import ru.ruscrafting.builder.paper.ArcBuilderPlugin
import java.time.Duration
import java.util.Locale
import java.util.UUID

class BuilderCommandBoundaryMockBukkitTest : FunSpec({
    test("world book offers stay stable without rescanning materials while confirmation revalidates cooldown") {
        withCommandFixture { fixture ->
            val player = fixture.player("BookOffer")
            val planId = UUID.randomUUID()
            val book = BuilderItemAmount("book", "minecraft:written_book", 1)
            val stone = BuilderItemAmount("stone", "minecraft:stone", 12)
            val plan = mockk<BuilderPlan> {
                every { id } returns planId
                every { kind } returns BuilderPlanKind.BUILD_BOOK
                every { changes } returns emptyList()
                every { costs } returns listOf(book, stone)
            }
            val project = mockk<BuilderConstructionProjectRecord> {
                every { projectTitle } returns "Stable offer"
                every { this@mockk.plan } returns plan
                every { bookCost } returns book
            }
            var started = System.currentTimeMillis() - Duration.ofHours(1).toMillis()
            val previous = mockk<BuilderConstructionProjectRecord> {
                every { playerId } returns player.uniqueId
                every { state } returns BuilderConstructionProjectState.COMPLETED
                every { applicationStartedAtMillis } answers { started }
            }
            var recordReads = 0
            var projectCount = 1
            val records = mockk<MutableMap<UUID, BuilderConstructionProjectRecord>> {
                every { size } answers { projectCount }
                every { values } answers { recordReads++; mutableListOf(previous) }
            }
            val previews = mockk<BuilderPreviewSessions> {
                every { plan(player.uniqueId) } returns plan
            }
            fun field(name: String) = BuilderToolsRuntime::class.java.getDeclaredField(name).apply { isAccessible = true }
            val previewsField = field("previews")
            val recordsField = field("constructionProjects")
            val originalPreviews = previewsField.get(fixture.runtime)
            val originalRecords = recordsField.get(fixture.runtime)
            @Suppress("UNCHECKED_CAST")
            val planned = field("plannedConstructionProjects").get(fixture.runtime) as MutableMap<UUID, BuilderConstructionProjectRecord>
            val current = BuilderToolsRuntime::class.java.getDeclaredMethod(
                "currentBookPreviewConfirmation", Player::class.java, Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            fun offer(world: Boolean) = current.invoke(fixture.runtime, player, world) as BuilderBookPreviewConfirmation
            previewsField.set(fixture.runtime, previews)
            recordsField.set(fixture.runtime, records)
            planned[planId] = project
            try {
                val first = offer(true)
                first.requiredMaterials shouldBe emptyList()
                offer(true) shouldBe first
                recordReads shouldBe 1
                verify(exactly = 0) { plan.costs }

                // An authoritative confirmation must see changed durable history even when its size is unchanged.
                started = System.currentTimeMillis() - 1_000L
                val authoritative = offer(false)
                authoritative.requiredMaterials shouldBe listOf(stone)
                (authoritative.cooldownRemaining > first.cooldownRemaining) shouldBe true
                recordReads shouldBe 2
                offer(true).cooldownRemaining shouldBe Duration.ofHours(12)
                recordReads shouldBe 2

                projectCount++
                offer(true)
                recordReads shouldBe 3
                fixture.grant(player, "arcbuild.book.cooldown.bypass")
                offer(true).cooldownRemaining shouldBe Duration.ZERO
                recordReads shouldBe 4
            } finally {
                previewsField.set(fixture.runtime, originalPreviews)
                recordsField.set(fixture.runtime, originalRecords)
                planned.remove(planId)
            }
        }
    }

    test("book panel input is claimed before a held book can use the world block behind it") {
        withCommandFixture { fixture ->
            val player = fixture.player("BookPanelInput")
            fixture.grant(player, "arcbuild.book.use")
            val behind = fixture.allowed.getBlockAt(0, 64, 0).also { it.type = Material.STONE }
            player.inventory.setItemInMainHand(BuildBookItems.create(BuildBookData("atelier-house.schem", "Book panel", blockCount = 1)))
            val presentationField = BuilderToolsRuntime::class.java.getDeclaredField("bookPreviewPresentation")
                .apply { isAccessible = true }
            val original = presentationField.get(fixture.runtime)
            val presentation = mockk<BuilderBookPreviewPresentation>()
            var hit = true
            every { presentation.intercept(player) } answers { hit }
            presentationField.set(fixture.runtime, presentation)
            try {
                for (action in listOf(Action.LEFT_CLICK_AIR, Action.LEFT_CLICK_BLOCK,
                    Action.RIGHT_CLICK_AIR, Action.RIGHT_CLICK_BLOCK)) {
                    val event = PlayerInteractEvent(player, action, player.inventory.itemInMainHand,
                        behind.takeIf { action == Action.LEFT_CLICK_BLOCK || action == Action.RIGHT_CLICK_BLOCK },
                        BlockFace.UP, EquipmentSlot.HAND)
                    fixture.runtime.onInteract(event)
                    event.isCancelled shouldBe true
                    fixture.messagesFor(player) shouldBe emptyList()
                    behind.type shouldBe Material.STONE
                }
                verify(exactly = 4) { presentation.intercept(player) }
                hit = false
                val outside = PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, player.inventory.itemInMainHand,
                    behind, BlockFace.UP, EquipmentSlot.HAND)
                fixture.runtime.onInteract(outside)
                // This fixture rejects unreviewed books: a miss must still reach that ordinary book path.
                fixture.messagesFor(player).isNotEmpty() shouldBe true
                fixture.runtime.runtimeHealthContribution().activeLeases shouldBe 0
            } finally {
                presentationField.set(fixture.runtime, original)
            }
        }
    }

    test("display editor completion requires its separate permission and works without umbrella") {
        withCommandFixture { fixture ->
            val builder = fixture.player("OrdinaryBuilder")
            fixture.grant(builder, "arcbuild.use")
            fixture.tab(builder, "dis") shouldBe listOf("disconnect")
            fixture.tab(builder, "display", "") shouldBe emptyList()
            fixture.assertRejected(builder, "нет доступа") {
                fixture.execute(builder, "display", "create", "block")
            }

            val decorator = fixture.player("DisplayDecorator")
            fixture.grant(decorator, "arcbuild.display")
            fixture.tab(decorator, "dis") shouldBe listOf("display")
            fixture.tab(decorator, "fill", "") shouldBe emptyList()
            fixture.tab(decorator, "display", "").isNotEmpty() shouldBe true
        }
    }

    test("system book completions work for admin-only players and console through command boundary") {
        withCommandFixture(listOf(
            "atelier-house.schem", "minecolonies/medieval/house.schem",
            "minecolonies/medieval/workshop", "minecolonies/asian/tower.schematic",
        )) { fixture ->
            val admin = fixture.player("GrocerMC")
            fixture.player("CodexQA_728")
            fixture.grant(admin, BuilderSystemBookIssuer.PERMISSION)
            fun complete(sender: CommandSender, vararg args: String) =
                fixture.command.tabComplete(sender, "builder", args)
            complete(admin, "sys") shouldBe listOf("systembook")
            complete(admin, "systembook", "") shouldBe listOf("atelier-house.schem", "give", "minecolonies/", "random")
            complete(admin, "systembook", "give", "") shouldBe listOf("CodexQA_728", "GrocerMC")
            complete(admin, "systembook", "give", "GrocerMC", "") shouldBe listOf("atelier-house.schem", "minecolonies/", "random")
            complete(admin, "systembook", "give", "GrocerMC", "random", "@") shouldBe listOf("@starter")
            complete(admin, "systembook", "ATELIER") shouldBe listOf("atelier-house.schem")
            complete(admin, "systembook", "GrocerMC", "") shouldBe listOf("atelier-house.schem", "minecolonies/", "random")
            complete(admin, "systembook", "minecolonies/") shouldBe listOf("minecolonies/asian/", "minecolonies/medieval/")
            complete(admin, "systembook", "GrocerMC", "minecolonies/me") shouldBe listOf("minecolonies/medieval/")
            complete(admin, "systembook", "random", "minecolonies/asian/") shouldBe listOf("minecolonies/asian/tower.schematic")
            complete(Bukkit.getConsoleSender(), "sys") shouldBe listOf("systembook")
            complete(Bukkit.getConsoleSender(), "systembook", "Gro") shouldBe listOf("GrocerMC")
            complete(Bukkit.getConsoleSender(), "systembook", "GrocerMC", "") shouldBe listOf("atelier-house.schem", "minecolonies/", "random")
            complete(Bukkit.getConsoleSender(), "systembook", "GrocerMC", "minecolonies/medieval/") shouldBe
                listOf("minecolonies/medieval/house.schem", "minecolonies/medieval/workshop")
            complete(Bukkit.getConsoleSender(), "systembook", "GrocerMC", "random", "minecolonies/") shouldBe
                listOf("minecolonies/asian/", "minecolonies/medieval/")
            complete(fixture.player("NoBooks"), "sys") shouldBe emptyList()

            for (label in listOf("builder", "arcbuilder:builder")) {
                fun client(prefix: String): List<String> {
                    val buffer = "/$label systembook $prefix"
                    val suggestions = SuggestionsBuilder(buffer, buffer.lastIndexOf(' ') + 1)
                    complete(admin, "systembook", prefix).forEach { suggestions.suggest(it) }
                    val event = AsyncPlayerSendSuggestionsEvent(admin, suggestions.build(), buffer)
                    fixture.runtime.onSendSuggestions(event)
                    return event.suggestions.list.map { it.text }
                }
                client("") shouldBe listOf("atelier-house.schem", "give", "minecolonies", "random")
                client("minecolonies") shouldBe listOf("minecolonies")
                client("minecolonies/") shouldBe listOf("minecolonies/asian", "minecolonies/medieval")
            }
        }
    }

    test("command suggestions keep each argument type prefix and terminal position") {
        withCommandFixture { fixture ->
            val player = fixture.player("CommandTypes")
            fixture.grant(player, "arcbuild.use")
            fun complete(vararg args: String) = fixture.command.tabComplete(player, "builder", args)

            complete("fill", "DIAMOND_BLOCK") shouldBe listOf("diamond_block")
            complete("fill", "diamond_block", "") shouldBe emptyList()
            complete("replace", "stone", "DIAMOND_BLOCK") shouldBe listOf("diamond_block")
            complete("replace", "КАМЕНЬ", "diamond_block", "CON") shouldBe listOf("confirm")
            complete("replace", "air", "diamond_block", "") shouldBe listOf("confirm")
            complete("replace", "not_a_material", "") shouldBe emptyList()
            complete("replace", "chest", "") shouldBe emptyList()
            complete("replace", "stone", "not_a_material", "") shouldBe emptyList()
            complete("replace", "stone", "air", "") shouldBe listOf("confirm")
            complete("replace", "stone", "cave_air", "") shouldBe emptyList()
            complete("replace", "stone", "void_air", "") shouldBe emptyList()
            complete("replace", "stone", "air", "confirm", "") shouldBe emptyList()
            complete("replace", "stone", "diamond_block", "confirm", "") shouldBe emptyList()
            complete("confirm", "B") shouldBe listOf("buy")
            complete("disconnect", "C") shouldBe listOf("confirm")
            complete("paste", "R") shouldBe listOf("rotate", "right")
            complete("crown", "radius", "") shouldBe (3..10).map(Int::toString)
            complete("crown", "PALETTE", "OAK") shouldBe listOf("oak_leaves")
            complete("crown", "birch_leaves", "") shouldBe (3..10).map(Int::toString)
            complete("crown", "stone", "") shouldBe emptyList()
            complete("crown", "shape", "round", "") shouldBe emptyList()
            for (root in listOf("help", "wand", "clear", "copy", "move", "deconstruct", "cancel", "undo", "status", "projects", "reload")) {
                complete(root, "") shouldBe emptyList()
            }
            for (terminal in listOf(arrayOf("confirm", "buy"), arrayOf("disconnect", "confirm"),
                arrayOf("paste", "right"), arrayOf("book", "menu"))) {
                complete(*terminal, "") shouldBe emptyList()
            }
        }
    }

    test("book suggestions follow the permissions of their command handlers") {
        withCommandFixture { fixture ->
            val reader = fixture.player("BookReader")
            fixture.grant(reader, "arcbuild.book.use")
            fixture.tab(reader, "book", "") shouldBe listOf("guide", "status", "confirm", "cancel", "menu")
            fixture.tab(reader, "BOOK", "M") shouldBe listOf("menu")
            fixture.tab(reader, "crown", "") shouldBe emptyList()
            fixture.tab(reader, "replace", "") shouldBe emptyList()

            val seller = fixture.player("BookSeller")
            fixture.grant(seller, "arcbuild.book.sell")
            fixture.tab(seller, "book", "") shouldBe listOf("guide", "status", "sell", "confirm", "cancel")

            val creator = fixture.player("BookCreator")
            fixture.grant(creator, "arcbuild.book.create")
            fixture.tab(creator, "book", "") shouldContain "activate"
            fixture.tab(creator, "book", "") shouldContain "copy"
            fixture.tab(creator, "book", "") shouldNotContain "draft"
            fixture.grant(creator, "arcbuild.copy")
            fixture.tab(creator, "book", "DR") shouldBe listOf("draft")
        }
    }

    test("move requires both existing copy and paste feature grants") {
        withCommandFixture { fixture ->
            val mover = fixture.player("MoveAccess")
            fixture.grant(mover, "arcbuild.copy")
            fixture.tab(mover, "mov") shouldBe emptyList()
            fixture.assertRejected(mover, "нет доступа") { fixture.execute(mover, "move") }
            fixture.grant(mover, "arcbuild.paste")
            fixture.tab(mover, "mov") shouldBe listOf("move")
            fixture.assertRejected(mover, "выдел") { fixture.execute(mover, "move") }
        }
    }

    test("bare builder opens the ARC guide as the player while explicit help keeps the command list") {
        withCommandFixture { fixture ->
            val player = fixture.player("NewBuilder")
            fixture.grant(player, "arcbuild.fill")
            val plain = PlainTextComponentSerializer.plainText()
            val provider = fixture.paper.createSimplePlugin("ARC")
            val guide = PluginCommandUtils.createPluginCommand("справка", provider)
            guide.setAliases(listOf("строитель"))
            guide.permission = "arc.help.ui.use"
            val calls = mutableListOf<String>()
            guide.setExecutor { sender, _, label, args ->
                if (sender === player && args.isEmpty()) calls += label
                true
            }
            fixture.paper.server.commandMap.register("arc", guide) shouldBe true
            val grant = player.addAttachment(provider, "arc.help.ui.use", true)
            val initialMenu = player.openInventory

            player.performCommand("builder") shouldBe true
            calls shouldBe listOf("строитель")
            fixture.messagesFor(player) shouldBe emptyList()
            player.openInventory shouldBe initialMenu

            grant.setPermission("arc.help.ui.use", false)
            fixture.assertProjectsFallback(player)

            grant.setPermission("arc.help.ui.use", true)
            player.performCommand("builder help") shouldBe true
            calls shouldBe listOf("строитель")
            val help = fixture.messagesFor(player).joinToString("\n") { plain.serialize(it) }
            help shouldContain "Инструменты строителя"
            help shouldContain "/builder wand"
            help shouldContain "/builder projects"

            player.inventory.setItemInMainHand(ItemStack(Material.ECHO_SHARD))
            player.performCommand("builder wand") shouldBe true
            val hint = player.inventory.itemInMainHand.itemMeta.lore().orEmpty()
                .single { plain.serialize(it).contains("/builder help") }
            hint.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
        }
    }

    test("without the ARC guide even a new builder can access returns and a foreign command never runs") {
        withCommandFixture { fixture ->
            val player = fixture.player("NoGuide")
            fixture.grant(player, "arcbuild.use")
            fixture.assertProjectsFallback(player)
            val foreign = PluginCommandUtils.createPluginCommand("строитель", fixture.plugin)
            var dispatched = false
            foreign.setExecutor { _, _, _, _ ->
                dispatched = true
                true
            }
            fixture.paper.server.commandMap.register("arcbuilder", foreign) shouldBe true
            fixture.assertProjectsFallback(player)
            dispatched shouldBe false
        }
    }

    test("an unbound or failing ARC guide still opens projects without a chat error") {
        withCommandFixture { fixture ->
            val player = fixture.player("GuideFallback")
            fixture.grant(player, "arcbuild.use")
            val provider = fixture.paper.createSimplePlugin("ARC")
            val guide = PluginCommandUtils.createPluginCommand("строитель", provider)
            fixture.paper.server.commandMap.register("arc", guide) shouldBe true
            fixture.assertProjectsFallback(player)
            guide.setExecutor { _, _, _, _ -> throw CommandException("Unavailable guide") }
            fixture.assertProjectsFallback(player)
        }
    }

    test("bare builder keeps its permission, game mode and world checks while explicit projects stays accessible") {
        withCommandFixture { fixture ->
            val player = fixture.player("MenuBoundaries")
            val initialMenu = player.openInventory
            fixture.assertRejected(player, "нет доступа") { fixture.execute(player) }
            player.openInventory shouldBe initialMenu

            fixture.grant(player, "arcbuild.use")
            player.gameMode = GameMode.SPECTATOR
            fixture.assertRejected(player, "режим недоступен") { fixture.execute(player) }
            player.openInventory shouldBe initialMenu

            player.gameMode = GameMode.SURVIVAL
            player.teleport(fixture.blocked.spawnLocation)
            fixture.assertRejected(player, "этом мире") { fixture.execute(player) }
            player.openInventory shouldBe initialMenu

            fixture.execute(player, "projects") shouldBe true
            player.openInventory.topInventory.getItem(47)?.type shouldBe Material.CHEST
        }
    }

    test("console sender receives player-only behavior without throwing") {
        withCommandFixture { fixture ->
            fixture.execute(Bukkit.getConsoleSender()) shouldBe true
            fixture.execute(Bukkit.getConsoleSender(), "fill", "stone") shouldBe true
            fixture.runtime.runtimeHealthContribution().activeLeases shouldBe 0
        }
    }

    test("player without any builder permission is denied before touching state") {
        withCommandFixture { fixture ->
            val player = fixture.player("NoAccess")
            fixture.assertRejected(player, "нет доступа") {
                fixture.execute(player, "fill", "stone")
            }
        }
    }

    test("ordinary player can toggle the personal placement assistant without builder permissions") {
        withCommandFixture { fixture ->
            val player = fixture.player("PlacementHelper")
            fixture.tab(player, "ass") shouldBe listOf("assist")
            fixture.tab(player, "assist", "") shouldBe listOf("on", "off")
            fixture.tab(player, "ASSIST", "OF") shouldBe listOf("off")
            fixture.tab(player, "assist", "on", "") shouldBe emptyList()

            fixture.assertRejected(player, "включ") { fixture.execute(player, "assist", "on") }
            fixture.assertRejected(player, "выключ") { fixture.execute(player, "assist") }
            fixture.assertRejected(player, "выключ") { fixture.execute(player, "assist", "off") }
        }
    }

    test("invalid assistant arguments preserve preference and off works outside building context") {
        withCommandFixture { fixture ->
            val player = fixture.player("HelperPreference")
            fixture.assertRejected(player, "включ") { fixture.execute(player, "assist", "on") }
            fixture.assertRejected(player, "/builder assist") { fixture.execute(player, "assist", "sideways") }
            fixture.assertRejected(player, "/builder assist") { fixture.execute(player, "assist", "off", "extra") }
            fixture.assertRejected(player, "выключ") { fixture.execute(player, "assist") }

            fixture.assertRejected(player, "включ") { fixture.execute(player, "assist", "on") }
            player.gameMode = GameMode.SPECTATOR
            player.teleport(fixture.blocked.spawnLocation)
            fixture.assertRejected(player, "выключ") { fixture.execute(player, "assist", "off") }
        }
    }

    test("umbrella permission reaches feature validation while another feature permission does not") {
        withCommandFixture { fixture ->
            val umbrella = fixture.player("Umbrella")
            fixture.grant(umbrella, "arcbuild.use")
            fixture.assertRejected(umbrella, "область ещё не выделена") {
                fixture.execute(umbrella, "fill", "stone")
            }

            val replaceOnly = fixture.player("ReplaceOnly")
            fixture.grant(replaceOnly, "arcbuild.replace")
            fixture.assertRejected(replaceOnly, "нет доступа") {
                fixture.execute(replaceOnly, "fill", "stone")
            }
        }
    }

    test("spectator player is rejected before feature planning") {
        withCommandFixture { fixture ->
            val player = fixture.player("Spectator")
            fixture.grant(player, "arcbuild.use")
            player.gameMode = GameMode.SPECTATOR
            fixture.assertRejected(player, "режим недоступен") {
                fixture.execute(player, "fill", "stone")
            }
        }
    }

    test("disallowed world is rejected before feature planning") {
        withCommandFixture { fixture ->
            val player = fixture.player("WrongWorld")
            fixture.grant(player, "arcbuild.use")
            player.teleport(fixture.blocked.spawnLocation)
            fixture.assertRejected(player, "этом мире") {
                fixture.execute(player, "fill", "stone")
            }
        }
    }

    test("malformed fill material is rejected without mutation") {
        withCommandFixture { fixture ->
            val player = fixture.player("BadFill")
            fixture.grant(player, "arcbuild.use")
            fixture.assertRejected(player, "материал нельзя") {
                fixture.execute(player, "fill", "not_a_real_block")
            }
        }
    }

    test("malformed replace arguments are rejected without mutation") {
        withCommandFixture { fixture ->
            val player = fixture.player("BadReplace")
            fixture.grant(player, "arcbuild.use")
            fixture.assertRejected(player, "материал нельзя") {
                fixture.execute(player, "replace", "stone", "dirt", "not-confirm")
            }
        }
    }

    test("malformed disconnect arguments are rejected even with a valid selection") {
        withCommandFixture { fixture ->
            val player = fixture.player("BadDisconnect")
            fixture.grant(player, "arcbuild.use", "arcbuild.disconnect")
            fixture.selectSmallArea(player)
            fixture.drainPlayerMessage(player)

            fixture.assertRejected(player, "материал нельзя") {
                fixture.execute(player, "disconnect", "not-confirm")
            }
        }
    }

    test("malformed paste mode is rejected without mutation") {
        withCommandFixture { fixture ->
            val player = fixture.player("BadPaste")
            fixture.grant(player, "arcbuild.use")
            fixture.assertRejected(player, "материал нельзя") {
                fixture.execute(player, "paste", "diagonal")
            }
        }
    }

    test("malformed confirm argument shows help without creating a lease") {
        withCommandFixture { fixture ->
            val player = fixture.player("BadConfirm")
            fixture.grant(player, "arcbuild.use")
            fixture.assertRejected(player, "Инструменты строителя") {
                fixture.execute(player, "confirm", "not-buy")
            }
        }
    }

    test("unauthorized tab completion does not leak feature commands") {
        withCommandFixture { fixture ->
            val noAccess = fixture.player("NoSuggestions")
            fixture.tab(noAccess, "") shouldBe listOf("assist")

            val fillOnly = fixture.player("FillSuggestions")
            fixture.grant(fillOnly, "arcbuild.fill")
            val suggestions = fixture.tab(fillOnly, "")
            suggestions shouldContain "fill"
            suggestions shouldNotContain "replace"
            suggestions shouldNotContain "disconnect"
            suggestions shouldNotContain "copy"
            suggestions shouldNotContain "paste"
            suggestions shouldNotContain "deconstruct"
            suggestions shouldNotContain "crown"
        }
    }

    test("reload safety detects volatile selection state instead of silently discarding it") {
        withCommandFixture { fixture ->
            val player = fixture.player("ReloadSelection")
            fixture.grant(player, "arcbuild.use")
            fixture.selectSmallArea(player)

            fixture.runtime.reloadBlocker() shouldBe BuilderToolsReloadBlocker.VOLATILE_PLAYER_STATE
        }
    }
})

private class CommandFixture(
    val paper: MockBukkitTestRuntime,
    val plugin: ArcBuilderPlugin,
    val runtime: BuilderToolsRuntime,
    val command: Command,
    val allowed: World,
    val blocked: World,
    private val messages: CommandMessageRecorder,
    private val targetCells: MutableMap<java.util.UUID, BuilderBlockPos>,
) : AutoCloseable {
    private val plain = PlainTextComponentSerializer.plainText()

    fun player(name: String): Player = paper.addPlayer(name).also {
        it.isOp = false
        it.setLocale(Locale.forLanguageTag("ru-RU"))
        it.gameMode = GameMode.SURVIVAL
        it.teleport(allowed.spawnLocation)
    }

    fun grant(player: Player, vararg permissions: String) {
        permissions.forEach { permission -> player.addAttachment(plugin, permission, true) }
        player.recalculatePermissions()
    }

    fun execute(sender: CommandSender, vararg args: String): Boolean =
        runtime.onCommand(sender, command, "builder", args)

    fun tab(player: Player, vararg args: String): List<String> =
        runtime.onTabComplete(player, command, "builder", args)

    fun messagesFor(player: Player): List<Component> = messages.forPlayer(player)

    fun assertProjectsFallback(player: Player) {
        player.performCommand("builder") shouldBe true
        messagesFor(player) shouldBe emptyList()
        val menu = player.openInventory.topInventory
        menu.getItem(10)?.type shouldBe Material.BARRIER
        val chest = checkNotNull(menu.getItem(47)?.itemMeta?.displayName())
        plain.serialize(chest) shouldBe "Сундук возвратов"
        player.closeInventory()
    }

    fun assertRejected(player: Player, expectedMessage: String, action: () -> Unit) {
        val beforeInventory = player.inventory.contents.map { it?.clone() }
        val beforeCursor = player.itemOnCursor.clone()
        val beforeBlock = player.world.getBlockAt(0, 64, 0).blockData.asString
        messages.clear()

        action()

        // Planner failures are delivered by a main-thread completion, including failed preflight.
        val deadline = System.nanoTime() + 5_000_000_000L
        while (messages.forPlayer(player).isEmpty() && System.nanoTime() < deadline) {
            paper.performTicks(1)
            Thread.yield()
        }
        messages.forPlayer(player)
            .joinToString("\n") { plain.serialize(it) }
            .lowercase() shouldContain expectedMessage.lowercase()
        player.inventory.contents.toList() shouldBe beforeInventory
        player.itemOnCursor shouldBe beforeCursor
        player.world.getBlockAt(0, 64, 0).blockData.asString shouldBe beforeBlock
        runtime.runtimeHealthContribution().activeLeases shouldBe 0
    }

    fun drainPlayerMessage(player: Player) {
        check(messages.forPlayer(player).isNotEmpty())
        messages.clear()
    }

    @Suppress("DEPRECATION")
    fun selectSmallArea(player: Player) {
        val firstTarget = BuilderBlockPos(allowed.uid, 0, 64, 0)
        val secondTarget = BuilderBlockPos(allowed.uid, 1, 64, 0)
        player.teleport(Location(allowed, .5, 64.0, 3.5))
        player.inventory.setItemInMainHand(org.bukkit.inventory.ItemStack(org.bukkit.Material.ECHO_SHARD))
        execute(player, "wand") shouldBe true
        val wand = player.inventory.itemInMainHand
        targetCells[player.uniqueId] = firstTarget
        val first = PlayerInteractEvent(
            player,
            Action.LEFT_CLICK_BLOCK,
            wand,
            allowed.getBlockAt(0, 64, 0),
            BlockFace.UP,
            EquipmentSlot.HAND,
        )
        paper.callEvent(first)
        first.isCancelled shouldBe true
        targetCells[player.uniqueId] = secondTarget
        val second = PlayerInteractEvent(
            player,
            Action.RIGHT_CLICK_BLOCK,
            wand,
            allowed.getBlockAt(1, 64, 0),
            BlockFace.UP,
            EquipmentSlot.HAND,
        )
        paper.callEvent(second)
        second.isCancelled shouldBe true
        runtime.selectionPanelView(player)?.selection shouldBe BuilderSelection(firstTarget, secondTarget)
    }

    override fun close() {
        runtime.close()
        paper.server.pluginManager.disablePlugin(plugin)
        ConfigManager.clear()
    }
}

private class CommandMessageRecorder {
    private val recorded = mutableListOf<RecordedCommandMessage>()

    fun record(player: Player, message: Component) {
        recorded += RecordedCommandMessage(player.uniqueId, message)
    }

    fun forPlayer(player: Player): List<Component> = recorded
        .filter { it.playerId == player.uniqueId }
        .map(RecordedCommandMessage::message)

    fun clear() = recorded.clear()
}

private data class RecordedCommandMessage(
    val playerId: java.util.UUID,
    val message: Component,
)

private class NoopBuilderDisplayRenderer : BuilderDisplayRenderer {
    override fun selection(player: Player, points: BuilderSelectionPoints, selection: BuilderSelection?) = Unit
    override fun clearSelection(playerId: java.util.UUID) = Unit
    override fun plan(player: Player, plan: BuilderPlan) = Unit
    override fun clearPlan(playerId: java.util.UUID) = Unit
    override fun clearPlayer(playerId: java.util.UUID) = Unit
    override fun open(site: ConstructionSite) = Unit
    override fun refresh(site: ConstructionSite) = Unit
    override fun close(playerId: java.util.UUID) = Unit
    override fun close() = Unit
}

private object UnusedCommandDraftStorage : BuilderDraftStorage {
    override fun prepare(creatorId: java.util.UUID, source: BuilderClipboard): Nothing =
        error("Draft persistence is outside the command-boundary fixture")

    override fun persist(prepared: ru.arc.autobuild.PreparedPlayerBuildBookTemplate): Nothing =
        error("Draft persistence is outside the command-boundary fixture")

    override fun inspectSchematic(buildingId: String): PlayerBuildBookDigestInspection =
        PlayerBuildBookDigestInspection.Missing

    override fun inspectContent(buildingId: String, expectedSha256: String): java.util.concurrent.CompletableFuture<PlayerBuildBookDigestInspection> =
        java.util.concurrent.CompletableFuture.completedFuture(PlayerBuildBookDigestInspection.Missing)

    override fun register(template: ru.arc.autobuild.PlayerBuildBookTemplate) = Unit
}

private fun withCommandFixture(
    systemBuildBookIds: List<String> = listOf("atelier-house.schem"),
    block: (CommandFixture) -> Unit,
) {
    failOnUnsupportedMockBukkitOperation {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            installArcVisualPacketBudgetFixture(plugin)
            try {
                val config = ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml").apply {
                    setBoolean("enabled", true)
                    setStringList("allowed-worlds", listOf("allowed"))
                    setBoolean("safety.require-coreprotect", false)
                    setBoolean("shop.enabled", false)
                    saveStrict()
                }
                BuilderToolsModule.shutdown()
                val messages = CommandMessageRecorder()
                val targetCells = mutableMapOf<java.util.UUID, BuilderBlockPos>()
                val runtime = BuilderToolsRuntime(
                    plugin = plugin,
                    config = BuilderToolsConfig(config).validated(),
                    displayRenderer = NoopBuilderDisplayRenderer(),
                    blockDataRotation = BuilderBlockDataRotation { data, _ -> data },
                    physicsUpdater = RecordingBuilderPhysicsUpdater(),
                    draftStorage = UnusedCommandDraftStorage,
                    bookSchematicVerifier = BuilderBookSchematicVerifier { _, _ -> true },
                    systemBuildBookResolver = { null },
                    systemBuildBookIds = systemBuildBookIds,
                    sendPlayerMessage = messages::record,
                    selectionTargetResolver = { player, _ -> targetCells[player.uniqueId] },
                )
                val command = checkNotNull(plugin.getCommand("builder"))
                command.setExecutor(runtime)
                command.tabCompleter = runtime
                paper.server.pluginManager.registerEvents(runtime, plugin)
                val allowed = paper.addSimpleWorld("allowed")
                val blocked = paper.addSimpleWorld("blocked")
                allowed.loadChunk(0, 0)
                blocked.loadChunk(0, 0)
                val deadline = System.nanoTime() + 5_000_000_000L
                while (runtime.runtimeHealthContribution().state != RuntimeHealthState.UP && System.nanoTime() < deadline) {
                    paper.performTicks(1)
                    Thread.yield()
                }
                runtime.runtimeHealthContribution().state shouldBe RuntimeHealthState.UP
                CommandFixture(paper, plugin, runtime, command, allowed, blocked, messages, targetCells).use(block)
            } finally {
                ConfigManager.clear()
            }
        }
    }
}
