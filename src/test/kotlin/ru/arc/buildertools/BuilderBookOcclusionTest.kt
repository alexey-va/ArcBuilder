package ru.arc.buildertools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.block.BlockFace
import org.bukkit.block.BlockSupport
import org.bukkit.block.data.BlockData
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.util.UUID
import java.util.function.LongPredicate

class BuilderBookOcclusionTest : FunSpec({
    val world = UUID.randomUUID()
    fun p(x: Int, y: Int, z: Int) = BuilderBlockPos(world, x, y, z)
    fun cube(size: Int) = buildMap {
        repeat(size) { x -> repeat(size) { y -> repeat(size) { z ->
            val position = p(x, y, z)
            put(position, position)
        } } }
    }
    val outside = p(8, 8, -6)
    val allSent = LongPredicate { true }

    test("a dense cube preserves every outside face and restores a pocket around a camera inside") {
        val blocks = cube(16)
        val mask = checkNotNull(BuilderBookOcclusion.create(blocks))
        val hidden = blocks.keys.filter { mask.hidden(it, outside, allSent) }
        hidden.size shouldBe 14 * 14 * 14
        hidden.all { it.x in 1..14 && it.y in 1..14 && it.z in 1..14 } shouldBe true
        hidden.count { !mask.hidden(it, p(8, 8, 8), allSent) } shouldBe 27
        mask.hidden(p(8, 8, 8), outside, allSent) shouldBe true
    }

    test("the selected window must contain all six opaque neighbours before a cell can disappear") {
        val blocks = cube(3)
        val center = p(1, 1, 1)
        val mask = checkNotNull(BuilderBookOcclusion.create(blocks))
        mask.hidden(center, outside, allSent) shouldBe true
        for (missing in listOf(p(0, 1, 1), p(2, 1, 1), p(1, 0, 1), p(1, 2, 1), p(1, 1, 0), p(1, 1, 2), center)) {
            BuilderBookOcclusion.create(blocks - missing) shouldBe null
        }
    }

    test("a camera in the empty diagonal between separated faces sees the original centre") {
        val center = p(0, 0, 0)
        val plus = listOf(center, p(-1, 0, 0), p(1, 0, 0), p(0, -1, 0), p(0, 1, 0), p(0, 0, -1), p(0, 0, 1))
        val mask = checkNotNull(BuilderBookOcclusion.create(plus.associateWith { it }))
        mask.nearCamera(outside) shouldBe false
        mask.hidden(center, outside, allSent) shouldBe true
        mask.nearCamera(p(1, 0, 1)) shouldBe true
        mask.hidden(center, p(1, 0, 1), allSent) shouldBe false
    }

    test("chunk boundaries use the recipient's sent chunks including negative coordinates") {
        for (offset in listOf(-17, -16, -1, 0, 15, 16)) {
            val center = p(offset, 1, offset)
            val positions = cube(3).keys.map { p(it.x + offset - 1, it.y, it.z + offset - 1) }
            val mask = checkNotNull(BuilderBookOcclusion.create(positions.associateWith { it }))
            val current = offset shr 4
            fun chunk(x: Int, z: Int) = (x.toLong() and 0xffffffffL) or (z.toLong() shl 32)
            val across = if ((offset and 15) == 0) current - 1 else current + 1
            mask.hidden(center, outside) { it != chunk(across, current) } shouldBe false
            mask.hidden(center, outside) { it != chunk(current, across) } shouldBe false
            mask.hidden(center, outside, allSent) shouldBe true
        }
    }

    test("partial shapes, transparent cubes and unsupported providers cannot cover a neighbour") {
        val state = mock<BlockData>()
        whenever(state.isOccluding).thenReturn(true)
        val faces = listOf(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN)
        for (face in faces) {
            BuilderBookOcclusion.fullCube(state) shouldBe false
            whenever(state.isFaceSturdy(face, BlockSupport.FULL)).thenReturn(true)
        }
        BuilderBookOcclusion.fullCube(state) shouldBe true
        whenever(state.isOccluding).thenReturn(false)
        BuilderBookOcclusion.fullCube(state) shouldBe false
        whenever(state.isOccluding).thenThrow(UnsupportedOperationException())
        BuilderBookOcclusion.fullCube(state) shouldBe false
    }
})
