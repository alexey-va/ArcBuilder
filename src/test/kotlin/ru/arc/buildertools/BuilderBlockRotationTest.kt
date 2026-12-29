package ru.arc.buildertools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Axis
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.Directional
import org.bukkit.block.data.Orientable
import org.bukkit.block.data.Rotatable
import org.bukkit.block.data.type.Piston
import org.bukkit.block.data.type.Slab
import org.bukkit.block.data.type.Stairs
import org.bukkit.block.data.type.TrapDoor
import ru.arc.paper.testing.MockBukkitTestRuntime

class BuilderBlockRotationTest : FunSpec({
    test("stairs turn clockwise on a copy and retain their half, shape and water") {
        MockBukkitTestRuntime.open().use {
            val stairs = (Material.OAK_STAIRS.createBlockData() as Stairs).apply {
                facing = BlockFace.WEST
                half = Bisected.Half.TOP
                shape = Stairs.Shape.INNER_RIGHT
                isWaterlogged = true
            }
            val before = stairs.asString
            val rotated = BuilderBlockRotation.step(stairs, forward = true) as Stairs

            rotated.facing shouldBe BlockFace.NORTH
            rotated.half shouldBe Bisected.Half.TOP
            rotated.shape shouldBe Stairs.Shape.INNER_RIGHT
            rotated.isWaterlogged shouldBe true
            stairs.asString shouldBe before
            BuilderBlockRotation.step(rotated, forward = false)?.asString shouldBe before
        }
    }

    test("a trapdoor turns backwards without changing its open or powered state") {
        MockBukkitTestRuntime.open().use {
            val trapdoor = (Material.OAK_TRAPDOOR.createBlockData() as TrapDoor).apply {
                facing = BlockFace.NORTH
                isOpen = true
                isPowered = true
            }
            val rotated = BuilderBlockRotation.step(trapdoor, forward = false) as TrapDoor

            rotated.facing shouldBe BlockFace.WEST
            rotated.isOpen shouldBe true
            rotated.isPowered shouldBe true
        }
    }

    test("six-way blocks include both vertical faces after the clockwise horizontal cycle") {
        MockBukkitTestRuntime.open().use {
            var data = Material.OBSERVER.createBlockData() as Directional
            data.facing = BlockFace.NORTH
            for (face in listOf(BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH)) {
                val next = BuilderBlockRotation.step(data, forward = true) as Directional
                next.facing shouldBe face
                (BuilderBlockRotation.step(next, forward = false) as Directional).facing shouldBe data.facing
                data = next
            }
        }
    }

    test("logs cycle through all three axes and wrap in reverse") {
        MockBukkitTestRuntime.open().use {
            val log = Material.OAK_LOG.createBlockData() as Orientable
            log.axis = Axis.X
            val next = BuilderBlockRotation.step(log, forward = true) as Orientable
            next.axis shouldBe Axis.Y
            (BuilderBlockRotation.step(next, forward = true) as Orientable).axis shouldBe Axis.Z
            (BuilderBlockRotation.step(log, forward = false) as Orientable).axis shouldBe Axis.Z
            log.axis shouldBe Axis.X
        }
    }

    test("rotatable data advances one sixteenth clockwise and wraps in reverse") {
        MockBukkitTestRuntime.open().use {
            var data = Material.OAK_SIGN.createBlockData() as Rotatable
            data.rotation = BlockFace.NORTH
            (BuilderBlockRotation.step(data, forward = false) as Rotatable).rotation shouldBe BlockFace.NORTH_NORTH_WEST
            val faces = List(16) {
                data = BuilderBlockRotation.step(data, forward = true) as Rotatable
                data.rotation
            }
            faces.first() shouldBe BlockFace.NORTH_NORTH_EAST
            faces[3] shouldBe BlockFace.EAST
            faces.last() shouldBe BlockFace.NORTH
            faces.distinct().size shouldBe 16
        }
    }

    test("slabs switch between top and bottom while a double slab stays intact") {
        MockBukkitTestRuntime.open().use {
            val slab = (Material.OAK_SLAB.createBlockData() as Slab).apply {
                type = Slab.Type.BOTTOM
                isWaterlogged = true
            }
            val top = BuilderBlockRotation.step(slab, forward = true) as Slab
            top.type shouldBe Slab.Type.TOP
            top.isWaterlogged shouldBe true
            BuilderBlockRotation.step(top, forward = false)?.asString shouldBe slab.asString
            slab.isWaterlogged = false
            slab.type = Slab.Type.DOUBLE
            BuilderBlockRotation.step(slab, forward = true) shouldBe null
            BuilderBlockRotation.step(slab, forward = false) shouldBe null
        }
    }

    test("coupled blocks, extended pistons and blocks without an orientation are skipped") {
        MockBukkitTestRuntime.open().use {
            for (material in listOf(Material.OAK_DOOR, Material.RED_BED, Material.CHEST, Material.PISTON_HEAD, Material.STONE)) {
                val data = material.createBlockData()
                BuilderBlockRotation.step(data, forward = true) shouldBe null
                BuilderBlockRotation.step(data, forward = false) shouldBe null
            }
            val piston = Material.PISTON.createBlockData() as Piston
            piston.isExtended = true
            BuilderBlockRotation.step(piston, forward = true) shouldBe null
        }
    }
})
