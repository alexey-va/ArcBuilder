package ru.arc.buildertools

import org.bukkit.Material
import org.bukkit.block.BlockFace

/** An open grid on the new face, with depth guides back to the clicked support. */
internal data class BuilderLayerPreview(
    val positions: List<BuilderBlockPos>,
    val face: BlockFace,
    val blockState: String,
) {
    data class Geometry(
        val grid: List<BuilderDisplayEdge>,
        val anchor: List<BuilderDisplayEdge>,
        val samples: List<BuilderDisplayEdge>,
    )

    fun geometry(): Geometry {
        val origin = positions.first()
        val cells = positions.map {
            when {
                face.modX != 0 -> it.z to it.y
                face.modY != 0 -> it.x to it.z
                else -> it.x to it.y
            }
        }

        // u and v run along the face. Depth starts at the support and increases outwards.
        fun box(u: Double, v: Double, depth: Double, width: Float, height: Float, length: Float): BuilderDisplayEdge {
            val n = if (face.modX + face.modY + face.modZ > 0) depth else 1.0 - depth - length
            return when {
                face.modX != 0 -> BuilderDisplayEdge(origin.x + n, v, u, length, height, width)
                face.modY != 0 -> BuilderDisplayEdge(u, origin.y + n, v, width, length, height)
                else -> BuilderDisplayEdge(u, v, origin.z + n, width, height, length)
            }
        }

        val grid = buildList {
            // Thinner uprights avoid coplanar faces at both crossings and end caps.
            runs(cells) { start, row, count ->
                add(box(start - .012, row - .012, .988, count + .024f, .024f, .024f))
            }
            runs(cells.map { (u, v) -> v to u }) { start, column, count ->
                add(box(column - .010, start + .012, .993, .020f, count - .024f, .014f))
            }
        }
        val (u, v) = cells.first()
        // A ring of eight has the same grid as a filled square. Mark every additional
        // cell with its own material, leaving the aimed support clear in the centre.
        val samples = cells.drop(1).map { (x, y) -> box(x + .35, y + .35, .085, .30f, .30f, .30f) }
            .ifEmpty { listOf(box(u + .06, v + .06, .06, .32f, .32f, .32f)) }
        val rim = grid.size + samples.size + 8 <= MAX_COMPACT_PREVIEW_DISPLAYS
        val anchor = buildList {
            for (i in 0..1) {
                if (rim) {
                    add(box(u - .018, v + i - .018, .006, 1.036f, .036f, .036f))
                    add(box(u + i - .018, v + .018, .006, .036f, .964f, .036f))
                }
                val start = if (rim) .042 else .006
                for (j in 0..1) add(box(u + i - .015, v + j - .015, start, .030f, .030f, (.988 - start).toFloat()))
            }
        }
        return Geometry(grid, anchor, samples)
    }

    /**
     * Share common edges and merge only contiguous segments. Each side-connected
     * cell extends two lines and adds at most one, so nine cells need at most
     * twelve rails even for a zigzag. A hole keeps all four of its boundaries.
     */
    private inline fun runs(cells: List<Pair<Int, Int>>, emit: (Int, Int, Int) -> Unit) {
        val rows = mutableMapOf<Int, MutableSet<Int>>()
        for ((u, v) in cells) {
            rows.getOrPut(v) { mutableSetOf() }.add(u)
            rows.getOrPut(v + 1) { mutableSetOf() }.add(u)
        }
        for ((row, columns) in rows) for (start in columns) {
            if (start - 1 in columns) continue
            var end = start + 1
            while (end in columns) end++
            emit(start, row, end - start)
        }
    }

    companion object {
        val GRID = Material.DIAMOND_BLOCK
        val ANCHOR = Material.GOLD_BLOCK
    }
}
