package ru.arc.buildertools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Player
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.util.function.LongPredicate
import kotlin.math.floor

class BuilderLayerPreviewTest : FunSpec({
    val origin = BuilderBlockPos(UUID(0, 1), -5, 65, -2)
    fun preview(cells: List<BuilderBlockPos>, face: BlockFace = BlockFace.SOUTH) =
        BuilderLayerPreview(cells, face, "minecraft:oak_planks").geometry()

    test("on all six faces the grid is one block out from the support and the sample is off centre") {
        for (face in BuilderPlacementAssistGeometry.cardinalFaces) {
            val geometry = preview(listOf(origin), face)
            geometry.grid.size shouldBe 4
            geometry.anchor.size shouldBe 8
            for (edge in geometry.grid) {
                val distance = (edge.x + edge.scaleX / 2 - origin.x - .5) * face.modX +
                    (edge.y + edge.scaleY / 2 - origin.y - .5) * face.modY +
                    (edge.z + edge.scaleZ / 2 - origin.z - .5) * face.modZ
                distance shouldBe (.5 plusOrMinus .000001)
            }
            val sample = geometry.samples.single()
            val axes = listOf(sample.x - origin.x, sample.y - origin.y, sample.z - origin.z)
            axes.all { it > 0 && it + sample.scaleX < 1 } shouldBe true
            axes.count { it + sample.scaleX < .5 } shouldBe if (face.modX + face.modY + face.modZ > 0) 3 else 2
        }
    }

    test("lines stop at gaps and only the future blocks around a hole get material samples") {
        val square = (0..2).flatMap { x -> (0..2).map { y -> origin.copy(x = origin.x + x, y = origin.y + y) } }
        val ring = square - square[4]
        val geometry = preview(ring)
        geometry.grid.size shouldBe 8
        geometry.samples.map { sample ->
            origin.copy(x = floor(sample.x).toInt(), y = floor(sample.y).toInt())
        } shouldBe ring.drop(1)
        val open = preview(ring - square[5])
        open.grid.any { edge ->
            edge.x < origin.x + 1.5 && edge.x + edge.scaleX > origin.x + 1.5 &&
                edge.y < origin.y + 3 && edge.y + edge.scaleY > origin.y + 3
        } shouldBe false
    }

    test("the adjacent material sample leaves the crosshair clear when aiming obliquely at a wall") {
        val sample = preview(listOf(origin, origin.copy(x = origin.x + 1))).samples.single()
        val eye = Vector(origin.x + 3.8, origin.y + .62, origin.z + 2.8)
        val aim = Vector(origin.x + .5, origin.y + .5, origin.z.toDouble()).subtract(eye)
        val box = BoundingBox(sample.x, sample.y, sample.z, sample.x + sample.scaleX,
            sample.y + sample.scaleY, sample.z + sample.scaleZ)
        box.rayTrace(eye, aim, aim.length()) shouldBe null
    }

    test("a full square, a long row and a staircase fit the same atomic cursor budget") {
        val square = BuilderLayerShape.cells(9) { true }.map { origin.copy(x = origin.x + it.u, y = origin.y + it.v) }
        val row = (0..8).map { origin.copy(x = origin.x + it) }
        val stairs = (0..8).map { origin.copy(x = origin.x + it / 2, y = origin.y + (it + 1) / 2) }
        for (cells in listOf(square, row, stairs)) for (count in 1..cells.size) {
            val geometry = preview(cells.take(count))
            (geometry.grid.size <= count + 3) shouldBe true
            (geometry.grid.size + geometry.anchor.size + geometry.samples.size <= MAX_COMPACT_PREVIEW_DISPLAYS) shouldBe true
        }
    }

    test("the wand waits for its own complete frame, preserves cursor IDs and restores the other tool on clear") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("LayerPreviewTest")
            val world = paper.addSimpleWorld("layer-preview")
            val owner = paper.addPlayer("LayerOwner")
            owner.teleport(world.getBlockAt(4, 64, 4).location)
            val sent = mutableListOf<List<BuilderPacketDisplay>>()
            var admitted = emptyList<BuilderPacketDisplay>()
            val compact = object : BuilderPreviewConnection {
                override val identity = Any()
                override fun submit(desired: List<BuilderPacketDisplay>, forceResetIds: Set<Int>) { sent += desired }
                override fun isAdmitted(desired: List<BuilderPacketDisplay>) = desired == admitted
            }
            val packets = object : BuilderPreviewPacketTransport {
                var next = 100
                override fun nextEntityId(world: World) = next++
                override fun blockStateId(blockData: BlockData) = if (blockData.material == Material.OAK_PLANKS) 1 else 2
                override fun connection(player: Player): BuilderPreviewConnection = error("Wand entered the bulk stream")
                override fun targetConnection(player: Player): BuilderPreviewConnection {
                    player.uniqueId shouldBe owner.uniqueId
                    return compact
                }
            }
            LifecycleTaskScope(scheduler = TestTaskScheduler()).use { tasks ->
                BuilderBlockDisplayRenderer(plugin, 32, 1f, false, 64.0, 20L, mockk(relaxed = true), tasks,
                    packets = packets, chunkVisibility = { LongPredicate { true } }).use { renderer ->
                    val cells = (1..9).map { BuilderBlockPos(world.uid, it, 64, 4) }
                    val data = Material.OAK_PLANKS.createBlockData()
                    renderer.placementAssist(owner, cells.first(), false)
                    val assist = sent.single()
                    renderer.layerPreview(owner, cells, data, BlockFace.UP) shouldBe false
                    admitted = sent.last()
                    admitted.size shouldBe MAX_COMPACT_PREVIEW_DISPLAYS
                    admitted.count { it.blockStateId == 1 } shouldBe 8
                    renderer.placementAssistReady(owner, cells.first(), false) shouldBe false
                    renderer.layerPreview(owner, cells, data, BlockFace.UP) shouldBe true
                    sent.size shouldBe 2
                    val moved = cells.map { it.copy(z = it.z + 1) }
                    renderer.layerPreview(owner, moved, data, BlockFace.UP) shouldBe false
                    sent.last().size shouldBe admitted.size
                    sent.last().zip(admitted).forEach { (after, before) ->
                        after.copy(z = before.z) shouldBe before
                        after.z - before.z shouldBe (1.0 plusOrMinus .000001)
                    }
                    renderer.clearLayerPreview(owner.uniqueId)
                    sent.last() shouldBe assist
                    renderer.clearPlayer(owner.uniqueId)
                    sent.last() shouldBe emptyList()
                }
            }
        }
    }
})
