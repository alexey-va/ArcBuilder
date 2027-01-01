package ru.arc.buildertools

import org.bukkit.block.BlockFace
import org.bukkit.block.BlockSupport
import org.bukkit.block.data.BlockData
import java.util.function.LongPredicate
import kotlin.math.abs

/** Snapshot only the cubes actually selected and rendered. Never use the full schematic as cover. */
internal class BuilderBookOcclusion<K> private constructor(
    private val interior: Map<K, BuilderBlockPos>,
) {
    val interiorKeys: Set<K> get() = interior.keys
    private val positions = interior.values.toHashSet()

    fun nearCamera(eye: BuilderBlockPos): Boolean {
        for (x in eye.x - 1..eye.x + 1) for (y in eye.y - 1..eye.y + 1) for (z in eye.z - 1..eye.z + 1) {
            if (eye.copy(x = x, y = y, z = z) in positions) return true
        }
        return false
    }

    fun hidden(key: K, eye: BuilderBlockPos, sent: LongPredicate): Boolean {
        val p = interior[key] ?: return false
        // A preview has no collision. Keep the cells around a camera that can walk through it.
        if (abs(p.x - eye.x) <= 1 && abs(p.y - eye.y) <= 1 && abs(p.z - eye.z) <= 1) return false
        // Only a neighbour across a chunk edge can be missing independently of this display.
        val x = p.x shr 4
        val z = p.z shr 4
        fun loaded(cx: Int, cz: Int) = sent.test((cx.toLong() and 0xffffffffL) or (cz.toLong() shl 32))
        return (p.x and 15 != 0 || loaded(x - 1, z)) && (p.x and 15 != 15 || loaded(x + 1, z)) &&
            (p.z and 15 != 0 || loaded(x, z - 1)) && (p.z and 15 != 15 || loaded(x, z + 1))
    }

    companion object {
        private val faces = arrayOf(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST,
            BlockFace.UP, BlockFace.DOWN)

        /** Called once per palette entry on the server thread. Stairs and fences may be occluding. */
        fun fullCube(data: BlockData): Boolean = try {
            data.isOccluding && faces.all { data.isFaceSturdy(it, BlockSupport.FULL) }
        } catch (_: Exception) {
            // An unsupported state must never hide a neighbouring block.
            false
        }

        /** Compute against the original set on a worker, so adjacent hidden cells cover each other. */
        fun <K> create(cubes: Map<BuilderBlockPos, K>): BuilderBookOcclusion<K>? {
            if (cubes.size < 7) return null
            val interior = mutableMapOf<K, BuilderBlockPos>()
            for ((p, key) in cubes) {
                if (p.copy(y = p.y + 1) in cubes && p.copy(y = p.y - 1) in cubes &&
                    p.copy(x = p.x + 1) in cubes && p.copy(x = p.x - 1) in cubes &&
                    p.copy(z = p.z + 1) in cubes && p.copy(z = p.z - 1) in cubes) {
                    interior[key] = p
                }
            }
            return if (interior.isEmpty()) null else BuilderBookOcclusion(interior)
        }
    }
}
