package ru.arc.buildertools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import ru.arc.buildertools.BuilderLayerShape.Cell
import ru.arc.paper.testing.MockBukkitTestRuntime

class BuilderHandToolsTest : FunSpec({
    test("a broad floor fills the centre and its eight neighbours before extending any edge") {
        val visits = mutableListOf<Cell>()
        val result = BuilderLayerShape.cells(64) { visits.add(it) }
        result.first() shouldBe Cell(0, 0)
        result.toSet() shouldBe (-1..1).flatMap { x -> (-1..1).map { y -> Cell(x, y) } }.toSet()
        visits shouldBe result
    }

    test("a one-block-wide wall grows along its top, bounded by stock and connected supports") {
        BuilderLayerShape.cells(4) { it.v == 0 && it.u >= 0 } shouldBe (0..3).map { Cell(it, 0) }
        BuilderLayerShape.cells(9) { it.v == 0 && it.u >= 0 && it.u != 2 } shouldBe listOf(Cell(0, 0), Cell(1, 0))
        BuilderLayerShape.cells(9) { it.u == it.v } shouldBe listOf(Cell(0, 0))
        BuilderLayerShape.cells(9) { it != Cell(0, 0) } shouldBe emptyList()
        BuilderLayerShape.cells(0) { error("no inventory") } shouldBe emptyList()
    }

    test("only tagged tools and the deployed string ID on a blaze rod work, regardless of item name") {
        MockBukkitTestRuntime.open().use {
            val key = NamespacedKey("builderswand", "builders_wand_id")
            val rod = ItemStack(Material.BLAZE_ROD)
            rod.editMeta { it.displayName(net.kyori.adventure.text.Component.text("Палочка строителя")) }
            BuilderHandTool.direct(rod) shouldBe null
            rod.editMeta { it.persistentDataContainer.set(key, PersistentDataType.INTEGER, 1) }
            BuilderHandTool.direct(rod) shouldBe null
            rod.editMeta { it.persistentDataContainer.set(key, PersistentDataType.STRING, "2") }
            BuilderHandTool.direct(rod) shouldBe null
            rod.editMeta { it.persistentDataContainer.set(key, PersistentDataType.STRING, "1") }
            BuilderHandTool.direct(rod) shouldBe BuilderHandTool.BUILDWAND
            val iron = ItemStack(Material.IRON_INGOT)
            iron.editMeta { it.persistentDataContainer.set(key, PersistentDataType.STRING, "1") }
            BuilderHandTool.direct(iron) shouldBe null
            for (tool in BuilderHandTool.entries) {
                val item = ItemStack(tool.material)
                item.editMeta { it.persistentDataContainer.set(tool.key, PersistentDataType.BYTE, 1) }
                BuilderHandTool.direct(item) shouldBe tool.takeUnless { it == BuilderHandTool.SELECTOR }
            }
        }
    }

    test("the two hand tools do not grant each other or fill") {
        for (feature in listOf(BuilderFeature.BUILDWAND, BuilderFeature.ROTATE)) {
            val grants = setOf(feature.canonicalPermission)
            BuilderPermissionPolicy.canUseAny(grants::contains) shouldBe true
            BuilderFeature.entries.filter { BuilderPermissionPolicy.canUse(it, grants::contains) } shouldBe listOf(feature)
            BuilderPermissionPolicy.canUse(feature, setOf("arcbuild.use")::contains) shouldBe true
            BuilderPermissionPolicy.canUse(feature, setOf("arcbuild.fill")::contains) shouldBe false
        }
    }
})
