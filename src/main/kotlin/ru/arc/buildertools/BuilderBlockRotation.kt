package ru.arc.buildertools

import org.bukkit.Axis
import org.bukkit.block.BlockFace
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.Directional
import org.bukkit.block.data.Orientable
import org.bukkit.block.data.Rotatable
import org.bukkit.block.data.type.Chest
import org.bukkit.block.data.type.Piston
import org.bukkit.block.data.type.Slab
import org.bukkit.block.data.type.TechnicalPiston

/** Changes one orientation property on a copy. The caller checks the world, block entity and support. */
internal object BuilderBlockRotation {
    private val directions = listOf(
        BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN,
    )
    private val axes = listOf(Axis.X, Axis.Y, Axis.Z)
    private val rotations = listOf(
        BlockFace.NORTH, BlockFace.NORTH_NORTH_EAST, BlockFace.NORTH_EAST, BlockFace.EAST_NORTH_EAST,
        BlockFace.EAST, BlockFace.EAST_SOUTH_EAST, BlockFace.SOUTH_EAST, BlockFace.SOUTH_SOUTH_EAST,
        BlockFace.SOUTH, BlockFace.SOUTH_SOUTH_WEST, BlockFace.SOUTH_WEST, BlockFace.WEST_SOUTH_WEST,
        BlockFace.WEST, BlockFace.WEST_NORTH_WEST, BlockFace.NORTH_WEST, BlockFace.NORTH_NORTH_WEST,
    )

    fun step(data: BlockData, forward: Boolean): BlockData? {
        if (BuilderReplaceController.isCoupledMultiBlock(data) || data is Chest || data is TechnicalPiston) return null
        if (data is Piston && data.isExtended) return null

        val copy = data.clone()
        when (copy) {
            is Directional -> copy.facing = next(copy.facing, directions.filter(copy.faces::contains), forward) ?: return null
            is Orientable -> copy.axis = next(copy.axis, axes.filter(copy.axes::contains), forward) ?: return null
            is Rotatable -> copy.rotation = next(copy.rotation, rotations, forward) ?: return null
            is Slab -> copy.type = when (copy.type) {
                Slab.Type.BOTTOM -> Slab.Type.TOP
                Slab.Type.TOP -> Slab.Type.BOTTOM
                Slab.Type.DOUBLE -> return null
            }
            else -> return null
        }
        return copy
    }

    private fun <T> next(current: T, cycle: List<T>, forward: Boolean): T? {
        val index = cycle.indexOf(current)
        if (index < 0 || cycle.size < 2) return null
        val delta = if (forward) 1 else -1
        return cycle[Math.floorMod(index + delta, cycle.size)]
    }
}
