package ru.arc.buildertools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentIteratorType
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.ItemStack
import ru.arc.config.ConfigManager
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.loadPlugin
import ru.ruscrafting.builder.paper.ArcBuilderPlugin
import java.util.UUID

class BuilderConstructionProjectsMenuMockBukkitTest : FunSpec({
    test("the personal returns chest stays available without a project and refreshes after a partial collection") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            BuilderToolsModule.shutdown()
            val owner = paper.addPlayer("ReturnOwner").also { it.gameMode = GameMode.SURVIVAL }
            val other = paper.addPlayer("OtherBuilder").also { it.gameMode = GameMode.CREATIVE }
            val balances = mutableMapOf(owner.uniqueId to 3_000_000_005L, other.uniqueId to 0L)
            val claims = mutableListOf<UUID>()
            val scope = LifecycleTaskScope()
            try {
                BuilderConstructionProjectsMenuManager(
                    plugin = plugin,
                    messages = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).messages(),
                    taskScope = scope,
                    projects = { emptyList() },
                    onTeleport = { _, _ -> error("No project to teleport to") },
                    onInspect = { _, _ -> error("No project to inspect") },
                    returnCount = { balances.getValue(it) },
                    claimReturns = {
                        claims += it.uniqueId
                        balances[it.uniqueId] = (balances.getValue(it.uniqueId) - 64).coerceAtLeast(0)
                    },
                ).use { menu ->
                    menu.open(owner)
                    menu.open(other)
                    val top = owner.openInventory.topInventory
                    top.getItem(10)?.type shouldBe Material.BARRIER
                    val chest = checkNotNull(top.getItem(47))
                    chest.type shouldBe Material.CHEST
                    val name = checkNotNull(chest.itemMeta.displayName())
                    plain(name) shouldBe "Сундук возвратов"
                    val lore = checkNotNull(chest.itemMeta.lore())
                    (listOf(name) + lore).forEach {
                        it.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
                    }
                    val text = lore.joinToString(" ", transform = ::plain)
                    text shouldContain "3000000005"
                    text shouldContain "только после 30 дней без входа в сеть RusCrafting"
                    text shouldContain "забрать, сколько поместится"
                    val left = lore.controls().single()
                    left.key() shouldBe "arc.ui.control.lmb"
                    left.fallback() shouldBe "ЛКМ"
                    plain(left.arguments().single().asComponent()) shouldBe "\uE53B"

                    click(paper, owner, 47, ClickType.RIGHT).isCancelled.shouldBeTrue()
                    claims shouldBe emptyList()
                    click(paper, owner, 47, ClickType.LEFT).isCancelled.shouldBeTrue()
                    paper.performTicks(1)
                    claims shouldBe listOf(owner.uniqueId)
                    plain(checkNotNull(owner.openInventory.topInventory.getItem(47)?.itemMeta?.lore())[1]) shouldContain "2999999941"
                    plain(checkNotNull(other.openInventory.topInventory.getItem(47)?.itemMeta?.lore())[1]) shouldBe
                        "Заменённых блоков в сундуке: 0"
                    click(paper, other, 47, ClickType.LEFT).isCancelled.shouldBeTrue()
                    claims shouldBe listOf(owner.uniqueId, other.uniqueId)
                }
            } finally {
                scope.close()
                ConfigManager.clear()
            }
        }
    }

    test("projects menu shows only the owners unfinished builds and separates left and right click actions") {
        ConfigManager.clear()
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<ArcBuilderPlugin>()
            BuilderToolsModule.shutdown()
            val owner = paper.addPlayer("ProjectOwner").also {
                it.gameMode = GameMode.CREATIVE
                it.setLocale(java.util.Locale.forLanguageTag("ru-RU"))
            }
            val other = paper.addPlayer("OtherBuilder")
            val world = paper.addSimpleWorld("projects-menu")
            val active = project(world.uid, owner.uniqueId, "Дом у реки", BuilderConstructionProjectState.WAITING_MATERIALS)
            val foreign = project(world.uid, other.uniqueId, "Чужой дом", BuilderConstructionProjectState.ACTIVE)
            val completed = project(world.uid, owner.uniqueId, "Готовый дом", BuilderConstructionProjectState.ACTIVE)
                .cancelled(1_800_000_000_100L)
            val teleports = mutableListOf<UUID>()
            val inspections = mutableListOf<UUID>()
            val scope = LifecycleTaskScope()
            try {
                BuilderConstructionProjectsMenuManager(
                    plugin = plugin,
                    messages = BuilderToolsConfig(ConfigManager.ofModule(plugin.dataPath, "builder-tools.yml")).messages(),
                    taskScope = scope,
                    projects = { listOf(foreign, completed, active) },
                    onTeleport = { _, record -> teleports += record.projectId },
                    onInspect = { _, record -> inspections += record.projectId },
                ).use { menu ->
                    menu.open(owner)
                    val inventory = owner.openInventory.topInventory
                    inventory.size shouldBe 54
                    val cards = (0 until inventory.size).mapNotNull(inventory::getItem)
                        .filter { it.type == Material.BOOK }
                    cards.size shouldBe 1
                    plain(checkNotNull(cards.single().itemMeta.displayName())) shouldContain "Дом у реки"
                    cards.single().itemMeta.lore().orEmpty().joinToString(" | ", transform = ::plain) shouldContain "не хватает"

                    click(paper, owner, 10, ClickType.LEFT).isCancelled.shouldBeTrue()
                    teleports shouldBe listOf(active.projectId)
                    inspections shouldBe emptyList()

                    menu.open(owner)
                    click(paper, owner, 10, ClickType.RIGHT).isCancelled.shouldBeTrue()
                    inspections shouldBe listOf(active.projectId)
                    val card = checkNotNull(owner.openInventory.topInventory.getItem(10))
                    card.itemMeta.lore().orEmpty().controls().map { it.key() } shouldBe
                        listOf("arc.ui.control.lmb", "arc.ui.control.rmb")

                    // The view was rendered before the world disappeared. A same-name world is a different target.
                    paper.server.unloadWorld(world, false).shouldBeTrue()
                    paper.addSimpleWorld("projects-menu")
                    click(paper, owner, 10, ClickType.LEFT).isCancelled.shouldBeTrue()
                    paper.performTicks(1)
                    val unavailable = checkNotNull(owner.openInventory.topInventory.getItem(10))
                    plain(checkNotNull(unavailable.itemMeta.displayName())) shouldContain "Дом у реки"
                    val lore = checkNotNull(unavailable.itemMeta.lore())
                    val notice = lore.joinToString(" ", transform = ::plain)
                    notice shouldContain "Мир временно недоступен."
                    notice shouldContain "10 64 10"
                    notice shouldNotContain "не хватает"
                    lore.controls() shouldBe emptyList()
                    click(paper, owner, 10, ClickType.LEFT).isCancelled.shouldBeTrue()
                    click(paper, owner, 10, ClickType.RIGHT).isCancelled.shouldBeTrue()
                    teleports shouldBe listOf(active.projectId)
                    inspections shouldBe listOf(active.projectId)
                    owner.openInventory.topInventory.size shouldBe 54
                }
            } finally {
                scope.close()
                ConfigManager.clear()
            }
        }
    }
})

private fun project(
    worldId: UUID,
    ownerId: UUID,
    title: String,
    state: BuilderConstructionProjectState,
): BuilderConstructionProjectRecord {
    val now = 1_800_000_000_000L
    val id = UUID.randomUUID()
    val book = amount(Material.BOOK)
    val stone = amount(Material.STONE, 12)
    val change = BuilderBlockChange(BuilderBlockPos(worldId, 10, 64, 10), "minecraft:dirt", "minecraft:stone")
    val plan = BuilderPlan(
        id = id,
        playerId = ownerId,
        kind = BuilderPlanKind.BUILD_BOOK,
        changes = listOf(change),
        costs = listOf(book, stone),
        rewards = emptyList(),
        createdAtMillis = now,
        expiresAtMillis = now + 60_000,
    )
    return BuilderConstructionProjectRecord(
        projectId = id,
        playerId = ownerId,
        playerName = "Builder",
        projectTitle = title,
        plan = plan,
        steps = listOf(BuilderConstructionStep(change, stone, null)),
        bookCost = book,
        state = state,
        cursor = 0,
        createdAtMillis = now,
        updatedAtMillis = now,
    ).validated()
}

private fun amount(material: Material, amount: Int = 1): BuilderItemAmount = BuilderItemAmount(
    itemBase64 = BuilderItemCodec.encodePrototype(ItemStack(material)),
    materialKey = material.key.toString(),
    amount = amount,
)

private fun click(
    paper: MockBukkitTestRuntime,
    player: org.bukkit.entity.Player,
    rawSlot: Int,
    type: ClickType,
): InventoryClickEvent = paper.callEvent(
    InventoryClickEvent(
        player.openInventory,
        InventoryType.SlotType.CONTAINER,
        rawSlot,
        type,
        InventoryAction.PICKUP_ALL,
    ),
)

private fun List<Component>.controls(): List<TranslatableComponent> =
    flatMap { it.iterable(ComponentIteratorType.DEPTH_FIRST) }.filterIsInstance<TranslatableComponent>()

private fun plain(component: Component): String =
    PlainTextComponentSerializer.plainText().serialize(component)
