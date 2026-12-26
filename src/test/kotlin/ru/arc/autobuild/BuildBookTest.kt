package ru.arc.autobuild

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.Style
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.arc.TestBase
import ru.arc.buildertools.BuilderBookAuctionToken
import ru.arc.buildertools.BuilderBookAuctionTokenCodec
import ru.arc.buildertools.BuilderClipboard
import ru.arc.buildertools.BuilderClipboardBlock
import ru.arc.buildertools.BuilderInventory
import ru.arc.buildertools.BuilderItemCodec
import ru.arc.buildertools.BuilderToolsConfiguration
import java.util.UUID

class BuildBookTest : TestBase() {
    @Test
    fun `nested extensionless and legacy schematic ids retain their exact codec identity`() {
        for (id in listOf("civs/myschema", "civs/myschema.schem", "civs/myschema.schematic")) {
            val data = BuildBookData(id, "House", blockCount = 1).validated()
            assertEquals(id, BuildBookCodec.read(BuildBookItems.create(data))?.buildingId)
        }
        for (id in listOf("../house", "civs/../house", "/house", "civs//house", "civs/./house")) {
            assertThrows(IllegalArgumentException::class.java) { BuildBookData(id, "House").validated() }
        }
    }

    @Test
    fun `system book volume and included materials survive codec and appear in lore`() {
        for ((count, unit) in listOf(
            0 to "блоков", 1 to "блок", 2 to "блока", 4 to "блока", 5 to "блоков",
            11 to "блоков", 12 to "блоков", 14 to "блоков", 21 to "блок", 111 to "блоков",
            1776 to "блоков", 5182 to "блока", 20_000 to "блоков",
        )) {
            val data = BuildBookData("cottage.schem", "Коттедж", blockCount = count, systemMaterialsIncluded = true).validated()
            val item = BuildBookItems.create(data)
            val restored = ItemStack.deserializeBytes(item.serializeAsBytes())
            assertEquals(data, BuildBookCodec.read(restored))
            val lore = restored.itemMeta.lore()!!.joinToString("\n") { PlainTextComponentSerializer.plainText().serialize(it) }
            assertTrue(lore.lines().contains("Объём: $count $unit"), lore)
            assertFalse(lore.contains("?"))
            assertFalse(lore.contains("понадобятся"))
        }
    }
    @Test
    fun `old metadata remains readable but a new physical book cannot display an unknown count`() {
        val old = BuildBookData("viking.schem", "Викинг")
        val item = ItemStack(Material.BOOK).also { BuildBookCodec.write(it, old) }
        assertEquals(old, BuildBookCodec.read(item))
        assertThrows(IllegalArgumentException::class.java) { BuildBookItems.create(old) }
    }

    @Test
    fun `repair restores volume in a legacy stack without changing aliases metadata or unrelated lore`() {
        val data = BuildBookData(
            "viking.schem", "Дом", BuildBookTransform(rotation = 90, offsetX = 1),
            cooldownSeconds = 12L, selectableBuildingIds = listOf("viking.schem", "second"),
        ).validated()
        val legacy = ItemStack(Material.BOOK, 3)
        BuildBookCodec.write(legacy, data)
        val foreign = NamespacedKey.fromString("test:unrelated")!!
        legacy.editMeta { meta ->
            meta.displayName(Component.text("Свой дом"))
            meta.persistentDataContainer.set(foreign, PersistentDataType.INTEGER, 81)
            meta.lore(listOf(Component.text("Подпись"), Component.text("Объём: ? блоков"), Component.text("Конец")))
        }
        val definition = SystemBuildBookDefinition("players/viking", "Дом", true, true, blockCount = 5182)
        val updated = checkNotNull(BuildBookCodec.withCatalogVolume(legacy) { definition })
        assertEquals(3, updated.amount)
        assertEquals(data.copy(blockCount = 5182, systemMaterialsIncluded = true), BuildBookCodec.read(updated))
        assertEquals(data, BuildBookCodec.read(legacy))
        assertEquals(81, updated.itemMeta.persistentDataContainer.get(foreign, PersistentDataType.INTEGER))
        assertEquals(legacy.itemMeta.displayName(), updated.itemMeta.displayName())
        val plain = PlainTextComponentSerializer.plainText()
        assertEquals(listOf("Подпись", "Объём: 5182 блока", "Конец"), updated.itemMeta.lore()!!.map(plain::serialize))
        val roundtrip = ItemStack.deserializeBytes(updated.serializeAsBytes())
        assertNull(BuildBookCodec.withCatalogVolume(roundtrip) { definition })
        val changed = checkNotNull(BuildBookCodec.withCatalogVolume(roundtrip) { definition.copy(blockCount = 0) })
        assertEquals(0, BuildBookCodec.read(changed)?.blockCount)
        assertEquals("Объём: 0 блоков", plain.serialize(changed.itemMeta.lore()!![1]))
        assertNull(BuildBookCodec.withCatalogVolume(legacy) { null })
        assertNull(BuildBookCodec.withCatalogVolume(legacy) { definition.copy(blockCount = null) })
        assertNull(BuildBookCodec.withCatalogVolume(ItemStack(Material.BOOK)) { error("vanilla") })
    }

    @Test
    fun `only supplied controls become white pack glyphs with vanilla text fallbacks`() {
        val data = BuildBookData("cabin", "Shift + ПКМ", blockCount = 5182, systemMaterialsIncluded = true)
        val plain = PlainTextComponentSerializer.plainText()
        for (selector in listOf(false, true)) {
            val book = data.copy(selectableBuildingIds = if (selector) listOf("cabin", "cottage") else emptyList())
            val item = BuildBookItems.create(book)
            val meta = ItemStack.deserializeBytes(item.serializeAsBytes()).itemMeta
            assertEquals(data.title, plain.serialize(checkNotNull(meta.displayName())))
            val lore = checkNotNull(meta.lore())
            val lines = lore.map(plain::serialize)
            assertTrue("Материалы включены" in lines)
            assertTrue(lines.none { "в воздух" in it || "Автор:" in it || "копии" in it || "?" in it })
            assertEquals(if (selector) 1 else 0, lines.count { "Домов на выбор: 2" in it })
            assertEquals(if (selector) 1 else 0, lines.count { "выбрать дом" in it })
            assertEquals(if (selector) 0 else 1, lines.count { "настроить" in it })
            val controls = lore.asSequence().flatMap { it.descendants() }.filterIsInstance<TranslatableComponent>().toList()
            assertEquals(listOf("rmb", "rmb", "shift", "rmb"), controls.map { it.key().removePrefix("arc.ui.control.") })
            for (control in controls) {
                val right = control.key() == "arc.ui.control.rmb"
                assertEquals(if (right) "ПКМ" else "Shift", control.fallback())
                val icon = control.arguments().single().asComponent() as TextComponent
                assertEquals(if (right) "\uE53C" else "\uE53D", icon.content())
                assertEquals(Style.DEFAULT_FONT, icon.font())
                assertEquals(NamedTextColor.WHITE, icon.color())
                assertEquals(TextDecoration.State.FALSE, icon.decoration(TextDecoration.ITALIC))
                assertEquals(TextDecoration.State.FALSE, icon.decoration(TextDecoration.BOLD))
            }
        }
    }

    @Test
    fun `repair replaces the former Spawn and Survival paragraph exactly once and keeps notes`() {
        val plain = PlainTextComponentSerializer.plainText()
        val definition = SystemBuildBookDefinition("cabin", "Дом", true, true, blockCount = 5182)
        for (oldAction in listOf("ПКМ в воздух — подготовить план строительства",
            "ПКМ по светящейся голограмме — открыть единое меню")) {
            val old = BuildBookData("cabin", "Дом", systemMaterialsIncluded = true)
            val item = ItemStack(Material.BOOK, 3)
            BuildBookCodec.write(item, old)
            item.editMeta { meta ->
                meta.displayName(Component.text("Свой дом"))
                meta.lore(listOf(
                    "Подпись", "Готова к строительству", "", "Объём: ? блоков", "Автор: Сервер", "",
                    "Цена новой копии: не копируется", "При строительстве: монеты не списываются",
                    "Материалы: полностью включены", "", "Управление",
                    "ПКМ по блоку — поставить или переставить предпросмотр", oldAction,
                    "Shift+ПКМ — открыть настройки", "Конец",
                ).map { Component.text(it) })
            }
            val updated = checkNotNull(BuildBookCodec.withCatalogVolume(item) { definition })
            val lines = checkNotNull(updated.itemMeta.lore()).map(plain::serialize)
            assertEquals("Подпись", lines.first())
            assertEquals("Конец", lines.last())
            assertEquals(3, updated.amount)
            assertEquals("Свой дом", plain.serialize(checkNotNull(updated.itemMeta.displayName())))
            assertEquals(old.copy(blockCount = 5182), BuildBookCodec.read(updated))
            assertEquals(1, lines.count { it == "Объём: 5182 блока" })
            assertEquals(1, lines.count { "по стрелкам" in it })
            assertTrue(lines.none { "?" in it || "в воздух" in it || "копируется" in it })
            assertNull(BuildBookCodec.withCatalogVolume(updated) { definition })
        }
    }

    @Test
    fun `placement advice follows the configured controls and remains stable after a reload`() {
        val data = BuildBookData("cabin", "Дом", blockCount = 1, systemMaterialsIncluded = true)
        val definition = SystemBuildBookDefinition("cabin", "Дом", true, true, blockCount = 1)
        val config = BuilderToolsConfiguration.current()
        val plain = PlainTextComponentSerializer.plainText()
        fun text(stack: ItemStack) = stack.itemMeta.lore()!!.map(plain::serialize)
        val built = BuildBookItems.create(data)
        assertTrue(text(built).any { "по стрелкам" in it })
        assertTrue(text(built).none { "по голограмме" in it })
        config.builder.setBoolean("preview.book-controls.enabled", false)
        try {
            val menu = checkNotNull(BuildBookCodec.withCatalogVolume(built) { definition })
            assertEquals(1, text(menu).count { "по голограмме" in it })
            assertTrue(text(menu).none { "по стрелкам" in it })
            assertEquals(text(BuildBookItems.create(data)), text(menu))
            assertEquals(data, BuildBookCodec.read(menu))
            assertNull(BuildBookCodec.withCatalogVolume(menu) { definition })
        } finally {
            config.builder.setBoolean("preview.book-controls.enabled", true)
        }
    }

    @Test
    fun `corrupt schema fields are ignored before a catalogue lookup`() {
        for (invalid in listOf("build_book_id", "build_book_schema")) {
            val item = BuildBookItems.create(BuildBookData("cabin", "Дом", blockCount = 1))
            item.editMeta { meta ->
                val key = checkNotNull(NamespacedKey.fromString("arc:$invalid"))
                meta.persistentDataContainer.set(key, PersistentDataType.BYTE, 1)
            }
            assertNull(BuildBookCodec.withCatalogVolume(item) { error("invalid PDC") })
        }
    }

    @Test
    fun `a catalogue lookup cannot modify a player book`() {
        val personal = BuildBookData("personal", "Дом", playerCreated = true, creatorId = UUID.randomUUID(), blockCount = 23)
        val stack = BuildBookItems.create(personal)
        assertNull(BuildBookCodec.withCatalogVolume(stack) { error("player book must not resolve") })
        assertEquals(personal, BuildBookCodec.read(stack))
    }

    @Test
    fun `selector choice survives serialization and consumes only one matching book`() {
        val data = BuildBookData("viking.schem", "Викинг", blockCount = 599, selectableBuildingIds = listOf("viking.schem", "cottage.schem")).validated()
        val stack = BuildBookItems.create(data).also { it.amount = 2 }
        val selected = data.copy(buildingId = "cottage.schem", title = "Коттедж").validated()
        val updated = BuildBookCodec.update(stack, selected)
        assertEquals(2, updated.amount)
        assertEquals(selected, BuildBookCodec.read(ItemStack.deserializeBytes(updated.serializeAsBytes())))
        assertEquals(data, BuildBookCodec.read(stack))
        val player = server.addPlayer("SelectorOwner")
        player.inventory.setItem(0, updated)
        val cost = BuilderItemCodec.aggregate(listOf(updated.clone().also { it.amount = 1 }))
        assertTrue(BuilderInventory.removeCosts(player.inventory, cost))
        assertEquals(1, player.inventory.getItem(0)!!.amount)
        assertEquals(selected, BuildBookCodec.read(player.inventory.getItem(0)!!))
    }

    @Test
    fun `selector rejects foreign choices duplicates and player blueprints`() {
        val data = BuildBookData("viking.schem", "Викинг", selectableBuildingIds = listOf("viking.schem", "cottage.schem"))
        assertThrows(IllegalArgumentException::class.java) { data.copy(buildingId = "other.schem").validated() }
        assertThrows(IllegalArgumentException::class.java) { data.copy(selectableBuildingIds = listOf("viking.schem", "viking.schem")).validated() }
        assertThrows(IllegalArgumentException::class.java) { data.copy(playerCreated = true, creatorId = UUID.randomUUID()).validated() }
        assertThrows(IllegalArgumentException::class.java) { data.copy(selectableBuildingIds = (0..256).map { "$it.schem" }).validated() }
    }

    @Test
    fun `cardinal rotation and local offsets share one transform`() {
        val transform = BuildBookTransform(rotation = 90, offsetX = 2, offsetY = -1, offsetZ = 3).validated()

        assertEquals(Triple(-3, -1, 2), transform.rotatedOffset(90))
        assertEquals(180, transform.rotate(90).rotation)
        assertEquals(0, transform.rotate(-90).rotation)
    }

    @Test
    fun `book placement is relative to the facing captured at copy time`() {
        assertEquals(0, BuildBookRelativeRotation.resolve(90, 90, 0))
        assertEquals(90, BuildBookRelativeRotation.resolve(180, 90, 0))
        assertEquals(180, BuildBookRelativeRotation.resolve(90, 90, 180))
        assertEquals(270, BuildBookRelativeRotation.resolve(0, 90, 0))
    }

    @Test
    fun `non-cardinal rotations are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            BuildBookTransform(rotation = 45).validated()
        }
    }

    @Test
    fun `offset editing is bounded by configuration`() {
        val maximum = BuildBookSettings.maxOffset
        val transform = BuildBookTransform(offsetX = maximum).offset(dx = 5)

        assertEquals(maximum, transform.offsetX)
    }

    @Test
    fun `book metadata round trips through PDC`() {
        val expected = BuildBookData(
            buildingId = "player-0123456789abcdef0123456789abcdef-0123456789abcdef0123.schem",
            title = "Дом у озера",
            transform = BuildBookTransform(270, 2, -1, 4),
            sourceRotation = 90,
            playerCreated = true,
            creatorId = UUID.randomUUID(),
            blockCount = 37,
            cooldownSeconds = 0,
        ).validated()

        val item = BuildBookItems.create(expected)

        assertEquals(expected, BuildBookCodec.read(item))
        assertTrue(item.itemMeta.lore().orEmpty().isNotEmpty())
    }

    @Test
    fun `draft and registered UUID metadata round trip without vanilla italics`() {
        val creator = UUID.randomUUID()
        val blueprint = UUID.randomUUID()
        val draft = BuildBookData(
            buildingId = "player-${creator.toString().replace("-", "")}-draft.schem",
            title = "Башня",
            playerCreated = true,
            creatorId = creator,
            creatorName = "Builder",
            blueprintId = blueprint,
            contentSha256 = "a".repeat(64),
            schematicSha256 = "b".repeat(64),
            blockCount = 42,
            cooldownSeconds = 0,
        ).validated()
        val registered = draft.copy(
            instanceId = UUID.randomUUID(),
            instanceGeneration = 1,
            issuePriceMinor = 12_345L,
            playerMaterials = listOf(
                BuildBookMaterialRequirement(Material.OAK_PLANKS, 32),
                BuildBookMaterialRequirement(Material.STONE, 64),
            ).let(BuildBookMaterialRequirements::normalize),
        ).validated()

        val draftItem = BuildBookItems.create(draft)
        val registeredItem = BuildBookItems.create(registered)

        for (data in listOf(draft, registered, registered.copy(deliveryPending = true))) {
            val old = BuildBookItems.create(data)
            old.editMeta { meta ->
                meta.displayName(Component.text("Моя башня"))
                meta.lore(listOf(
                    if (data.draft) "Черновик" else "Активна", "", "Объём: 42 блоков", "Автор: Builder", "",
                    "Цена новой копии: после расчёта", "При строительстве: монеты не списываются",
                    "Материалы: после расчёта", "", "Управление",
                    "ПКМ по блоку — поставить или переставить предпросмотр",
                    "ПКМ в воздух — подготовить план строительства", "Shift+ПКМ — открыть настройки",
                ).map { Component.text(it) })
            }
            if (data.available) {
                val locked = BuilderBookAuctionTokenCodec.attach(old,
                    BuilderBookAuctionToken(checkNotNull(data.instanceId), UUID.randomUUID()))
                assertNull(BuildBookCodec.withCatalogVolume(locked) { error("auction item") })
            }
            val upgraded = BuildBookCodec.withCatalogVolume(old) { error("private project") }
            if (data.deliveryPending) {
                assertNull(upgraded)
            } else {
                checkNotNull(upgraded)
                assertEquals(data, BuildBookCodec.read(upgraded))
                assertEquals(old.itemMeta.displayName(), upgraded.itemMeta.displayName())
                assertEquals(BuildBookItems.create(data).itemMeta.lore(), upgraded.itemMeta.lore())
                assertNull(BuildBookCodec.withCatalogVolume(upgraded) { error("private project") })
            }
        }

        assertEquals(draft, BuildBookCodec.read(draftItem))
        assertEquals(registered, BuildBookCodec.read(registeredItem))
        val preGenerationItem = registeredItem.clone().also { item ->
            item.editMeta { meta ->
                meta.persistentDataContainer.remove(checkNotNull(NamespacedKey.fromString("arc:build_book_instance_generation")))
            }
        }
        assertEquals(1, BuildBookCodec.read(preGenerationItem)?.instanceGeneration)
        assertTrue(checkNotNull(draftItem.itemMeta.displayName()).decoration(TextDecoration.ITALIC) == TextDecoration.State.FALSE)
        assertTrue(draftItem.itemMeta.lore().orEmpty().all { it.decoration(TextDecoration.ITALIC) == TextDecoration.State.FALSE })
        assertTrue(registeredItem.itemMeta.lore().orEmpty().all { it.decoration(TextDecoration.ITALIC) == TextDecoration.State.FALSE })
        val plainText = PlainTextComponentSerializer.plainText()
        val draftLore = draftItem.itemMeta.lore().orEmpty().map(plainText::serialize)
        val registeredLore = registeredItem.itemMeta.lore().orEmpty().map(plainText::serialize)
        assertTrue("Черновик" in draftLore)
        assertTrue("Цену активации увидите до оплаты." in draftLore)
        assertTrue(draftLore.none { "Цена новой копии" in it })
        assertTrue(registeredLore.any { it.contains("Цена новой копии: 123.45💰") })
        assertTrue(registeredLore.any { it.contains("За стройку монеты не списываются.") })
        assertTrue(registeredLore.any { it.contains("В выживании нужно принести") })
        assertTrue(registeredLore.any { it.contains("32 ×") })
        assertTrue(registeredLore.any { it.contains("64 ×") })
        val pending = BuildBookItems.create(registered.copy(deliveryPending = true)).itemMeta.lore()!!
        assertTrue(pending.none { it.descendants().any { child -> child is TranslatableComponent } })
        assertEquals(listOf("Подтверждаем выдачу книги", "Объём: 42 блока", "Автор: Builder",
            "Действия появятся после выдачи."), pending.map(plainText::serialize).filter(String::isNotBlank))
        val many = registered.copy(playerMaterials = BuildBookMaterialRequirements.normalize(
            listOf(Material.STONE, Material.DIRT, Material.SAND, Material.COBBLESTONE, Material.OAK_LOG,
                Material.CLAY, Material.SOUL_SAND, Material.ICE).map { BuildBookMaterialRequirement(it, 1) },
        ))
        val materialRows = BuildBookItems.create(many).itemMeta.lore()!!.map(plainText::serialize)
        assertEquals(6, materialRows.count { " × " in it })
        assertTrue("Ещё видов: 2" in materialRows)
        val coinGlyphs = registeredItem.itemMeta.lore().orEmpty()
            .flatMap { line -> line.descendants().filterIsInstance<TextComponent>().toList() }
            .filter { component -> component.content() == "💰" }
        assertEquals(1, coinGlyphs.size)
        assertTrue(coinGlyphs.all { component -> component.color() == NamedTextColor.WHITE })
        // MockBukkit 4.116.3 omits tooltipStyle when its ItemMeta copy constructor runs after editMeta.
        // Exercise the same production decorator directly so the assertion remains strict and is not skipped.
        val appearanceMeta = ItemStack(Material.BOOK).itemMeta
        BuildBookItems.applyAppearance(appearanceMeta, registered)
        assertEquals(NamespacedKey.fromString("lzblocks:tooltip/rare"), appearanceMeta.tooltipStyle)
    }

    @Test
    fun `system book presentation never exposes the schematic filename`() {
        val item = BuildBookItems.create(
            BuildBookData(
                buildingId = "viking.schem",
                title = "Стартовый дом",
                blockCount = 599,
            ).validated(),
        )
        val plain = PlainTextComponentSerializer.plainText()
        val visible = buildList {
            add(plain.serialize(checkNotNull(item.itemMeta.displayName())))
            addAll(item.itemMeta.lore().orEmpty().map(plain::serialize))
        }

        assertTrue(visible.none { ".schem" in it })
        assertTrue(visible.any { "Стартовый дом" in it })
    }

    @Test
    fun `active book texture is stable per instance and distributed across configured variants`() {
        val variants = (12160..12179).toList()
        val base = BuildBookData(
            buildingId = "player-book.schem",
            title = "Дом",
            playerCreated = true,
            creatorId = UUID.fromString("00000000-0000-0000-0000-000000000001"),
            creatorName = "Builder",
            blueprintId = UUID.fromString("00000000-0000-0000-0000-000000000002"),
            instanceId = UUID.fromString("00000000-0000-0000-0000-000000000003"),
            instanceGeneration = 1,
            issuePriceMinor = 0,
            contentSha256 = "a".repeat(64),
            schematicSha256 = "b".repeat(64),
        ).validated()

        val selected = BuildBookVariantModels.select(base, variants)
        assertEquals(selected, BuildBookVariantModels.select(base, variants))
        assertTrue(selected in variants)
        assertTrue(
            (1L..40L)
                .map { suffix ->
                    BuildBookVariantModels.select(
                        base.copy(instanceId = UUID(0L, suffix)).validated(),
                        variants,
                    )
                }
                .toSet()
                .size >= 16,
        )
    }

    @Test
    fun `player material requirements use a canonical bounded PDC representation`() {
        val encoded = BuildBookMaterialRequirements.encode(
            listOf(
                BuildBookMaterialRequirement(Material.STONE, 32),
                BuildBookMaterialRequirement(Material.OAK_PLANKS, 16),
                BuildBookMaterialRequirement(Material.STONE, 32),
            ),
        )

        assertEquals(
            listOf(
                BuildBookMaterialRequirement(Material.OAK_PLANKS, 16),
                BuildBookMaterialRequirement(Material.STONE, 64),
            ),
            BuildBookMaterialRequirements.decode(encoded),
        )
    }

    @Test
    fun `long player title is compacted without splitting Unicode code points`() {
        val title = "Очень длинное название уютного дома у озера 🏡"
        val compact = BuildBookItems.compactTitle(title, 28)

        assertTrue(compact.endsWith("…"))
        assertTrue(compact.codePointCount(0, compact.length) <= 29)
        assertFalse(compact.contains('\uFFFD'))
    }

    @Test
    fun `PDC book without current schema is rejected`() {
        val item = ItemStack(Material.BOOK)
        item.editMeta { meta ->
            meta.persistentDataContainer.set(
                checkNotNull(NamespacedKey.fromString("arc:build_book_id")),
                PersistentDataType.STRING,
                "house.schem",
            )
        }

        assertNull(BuildBookCodec.read(item))
    }

    @Test
    fun `material transaction requires and consumes the exact build book`() {
        val player = server.addPlayer("BookBuilder")
        val data = BuildBookData(
            buildingId = "house.schem",
            title = "Дом",
            playerCreated = true,
            creatorId = player.uniqueId,
            blockCount = 2,
            cooldownSeconds = 0,
        ).validated()
        val buildBook = BuildBookItems.create(data)
        val costs = BuilderItemCodec.aggregate(listOf(buildBook, ItemStack(Material.STONE, 2)))

        player.inventory.addItem(ItemStack(Material.BOOK), ItemStack(Material.STONE, 2))
        assertFalse(BuilderInventory.canApply(player, costs, emptyList(), null, 0))

        player.inventory.clear()
        player.inventory.addItem(buildBook, ItemStack(Material.STONE, 2))
        assertTrue(BuilderInventory.canApply(player, costs, emptyList(), null, 0))
        assertTrue(BuilderInventory.removeCosts(player.inventory, costs))
        assertTrue(player.inventory.storageContents.filterNotNull().none { BuildBookCodec.matches(it, data) })
        assertFalse(player.inventory.contains(Material.STONE))
    }

    @Test
    fun `content addressed player schematic names are stable and owner scoped`() {
        val owner = UUID.randomUUID()
        val now = System.currentTimeMillis()
        val first = clipboard(now, "minecraft:stone")
        val same = clipboard(now + 1, "minecraft:stone")
        val changed = clipboard(now, "minecraft:oak_planks")

        assertEquals(PlayerBuildBookStore.fileName(owner, first), PlayerBuildBookStore.fileName(owner, same))
        assertNotEquals(PlayerBuildBookStore.fileName(owner, first), PlayerBuildBookStore.fileName(owner, changed))
        assertNotEquals(PlayerBuildBookStore.fileName(owner, first), PlayerBuildBookStore.fileName(UUID.randomUUID(), first))
    }

    @Test
    fun `player schematic reuses a full content address and rejects an address mismatch`() {
        val owner = UUID.randomUUID()
        val source = clipboard(System.currentTimeMillis(), "minecraft:oak_planks")
        val prepared = PreparedPlayerBuildBookTemplate(
            creatorId = owner,
            fileName = PlayerBuildBookStore.fileName(owner, source),
            contentSha256 = PlayerBuildBookStore.contentSha256(source),
            blockCount = source.blocks.size,
            writeSchematic = { output -> output.write("stable-schematic".toByteArray()) },
        )
        val configuration = BuilderToolsConfiguration.current()
        val storageSettings = PlayerBuildBookStorageSettings(
            configuration.dataRoot,
            configuration.settings.schematicsRoot,
            BuildBookSettings.maxBooksPerPlayer,
        )

        val first = PlayerBuildBookStore.persist(prepared, storageSettings)
        val repeated = PlayerBuildBookStore.persist(
            prepared.copy(writeSchematic = { output -> output.write("same-content-new-metadata".toByteArray()) }),
            storageSettings,
        )

        assertEquals(first, repeated)
        assertTrue(first.buildingId.contains(prepared.contentSha256))
        val inspection = java.util.concurrent.CompletableFuture.supplyAsync {
            PlayerBuildBookStore.inspectSchematic(first.buildingId, storageSettings)
        }.join()
        assertEquals(PlayerBuildBookDigestInspection.Ready(first.schematicSha256), inspection)

        val collision = prepared.copy(
            contentSha256 = "f".repeat(64),
            writeSchematic = { output -> output.write("different-schematic".toByteArray()) },
        )
        assertThrows(IllegalArgumentException::class.java) { PlayerBuildBookStore.persist(collision, storageSettings) }
    }

    private fun clipboard(now: Long, blockData: String) = BuilderClipboard(
        blocks = listOf(BuilderClipboardBlock(0, 0, 0, blockData)),
        sizeX = 2,
        sizeY = 1,
        sizeZ = 1,
        createdAtMillis = now,
        expiresAtMillis = now + 60_000,
    ).validated(100)
}

private fun Component.descendants(): Sequence<Component> = sequence {
    yield(this@descendants)
    children().forEach { child -> yieldAll(child.descendants()) }
}
