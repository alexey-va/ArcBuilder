package ru.arc.buildertools

import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.attribute.Attribute
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.BlockData
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.util.BoundingBox
import java.util.UUID
import kotlin.math.abs
import kotlin.math.min

internal enum class BuilderHandTool(val material: Material, val path: String, val feature: BuilderFeature?) {
    SELECTOR(Material.ECHO_SHARD, "wand", null),
    ROTATE(Material.IRON_INGOT, "rotate", BuilderFeature.ROTATE),
    BUILDWAND(Material.BLAZE_ROD, "buildwand", BuilderFeature.BUILDWAND);

    val key = NamespacedKey("arcbuilder", if (path == "wand") "builder_selector" else "builder_$path")

    companion object {
        private val legacy = NamespacedKey("builderswand", "builders_wand_id")

        fun direct(item: ItemStack): BuilderHandTool? {
            val tool = when (item.type) {
                Material.IRON_INGOT -> ROTATE
                Material.BLAZE_ROD -> BUILDWAND
                else -> return null
            }
            val tags = item.itemMeta?.persistentDataContainer ?: return null
            return tool.takeIf {
                tags.has(it.key, PersistentDataType.BYTE) && tags.get(it.key, PersistentDataType.BYTE) == 1.toByte() ||
                    it == BUILDWAND && tags.has(legacy, PersistentDataType.STRING) && tags.get(legacy, PersistentDataType.STRING) == "1"
            }
        }
    }
}

/** Explore only through accepted neighbours. Prefer a centred square, then extend narrow rows. */
internal object BuilderLayerShape {
    const val LIMIT = 9
    data class Cell(val u: Int, val v: Int)

    fun cells(limit: Int, accept: (Cell) -> Boolean): List<Cell> {
        val result = mutableListOf<Cell>()
        val pending = linkedSetOf(Cell(0, 0))
        val seen = mutableSetOf<Cell>()
        while (pending.isNotEmpty() && result.size < min(limit, LIMIT)) {
            val next = pending.minBy { it.u * it.u + it.v * it.v }
            pending.remove(next)
            if (!seen.add(next) || !accept(next)) continue
            result.add(next)
            val (u, v) = next
            pending.add(Cell(u + 1, v))
            pending.add(Cell(u - 1, v))
            pending.add(Cell(u, v + 1))
            pending.add(Cell(u, v - 1))
        }
        return result
    }
}

/** Bounded, main-thread planning. Never changes the world or spends inventory. */
internal class BuilderHandTools(
    private val host: BuilderPlanningHost,
    private val safety: BuilderBlockSafety,
    private val renderer: BuilderDisplayRenderer,
    private val maximumRange: Double,
    private val maximumChanges: Int,
) {
    data class Action(
        val kind: BuilderPlanKind, val changes: List<BuilderBlockChange>,
        val costs: List<BuilderItemAmount> = emptyList(), val origin: BuilderBlockPos? = null,
    )

    private data class Layer(val origin: BuilderBlockPos, val face: BlockFace, val data: String, val cells: List<BuilderBlockPos>)
    private val shown = mutableMapOf<UUID, Layer?>()

    fun clear(id: UUID) {
        if (id in shown) {
            shown.remove(id)
            renderer.clearLayerPreview(id)
        }
    }

    fun refresh(player: Player) {
        try {
            val hit = hit(player) ?: return clear(player.uniqueId)
            val block = hit.hitBlock ?: return clear(player.uniqueId)
            val face = hit.hitBlockFace ?: return clear(player.uniqueId)
            // Keep aiming responsive, but stagger the cost of stationary claim and entity checks.
            val previous = shown[player.uniqueId]
            if (previous != null && previous.origin == block.position() && previous.face == face &&
                (Bukkit.getCurrentTick() + player.entityId) % 6 != 0) return
            val layer = layer(player, block, face)
            shown[player.uniqueId] = null
            if (renderer.layerPreview(player, layer.cells, blockData(block), face)) {
                shown[player.uniqueId] = layer
            }
        } catch (_: BuilderUserFailure) {
            clear(player.uniqueId)
        }
    }

    fun plan(player: Player, tool: BuilderHandTool, block: Block, face: BlockFace, forward: Boolean): Action {
        val hit = hit(player)
        if (hit?.hitBlock != block || tool == BuilderHandTool.BUILDWAND && hit.hitBlockFace != face) {
            throw BuilderUserFailure(if (tool == BuilderHandTool.BUILDWAND) "buildwand.changed" else "errors.too-far")
        }
        if (tool == BuilderHandTool.ROTATE) {
            host.ensureMutable(player, block, block.type)
            if (!safety.isSafeExisting(block)) throw BuilderUserFailure("rotate.unsupported")
            val before = block.blockData
            val after = BuilderBlockRotation.step(before, forward) ?: throw BuilderUserFailure("rotate.unsupported")
            if (!safety.isSafePlacement(after) || !fits(block, after)) throw BuilderUserFailure("rotate.unsupported")
            val change = BuilderBlockChange(block.position(), before.asString, after.asString)
            return Action(BuilderPlanKind.ROTATE, listOf(change))
        }
        val fresh = layer(player, block, face)
        val data = blockData(block)
        if (shown[player.uniqueId] != fresh || !renderer.layerPreview(player, fresh.cells, data, face)) {
            clear(player.uniqueId)
            throw BuilderUserFailure("buildwand.changed")
        }
        val item = checkNotNull(BuilderPlacementCost.itemOrNull(data))
        val costs = if (BuilderGameModePolicy.usesInventory(player.gameMode)) {
            item.amount *= fresh.cells.size
            BuilderItemCodec.aggregate(listOf(item))
        } else emptyList()
        val changes = fresh.cells.map {
            BuilderBlockChange(it, block.world.getBlockAt(it.x, it.y, it.z).blockData.asString, fresh.data)
        }
        return Action(BuilderPlanKind.BUILDWAND, changes, costs, fresh.origin)
    }

    /** Recheck support, target occupancy and access after the journal write, immediately before mutation. */
    fun validate(player: Player, plan: BuilderPlan, target: Block, after: BlockData) {
        when (plan.kind) {
            BuilderPlanKind.ROTATE -> {
                host.ensurePermission(player, BuilderFeature.ROTATE)
                if (!safety.isSafeExisting(target) || !fits(target, after)) throw BuilderUserFailure("rotate.unsupported")
            }
            BuilderPlanKind.BUILDWAND -> {
                host.ensurePermission(player, BuilderFeature.BUILDWAND)
                val origin = checkNotNull(plan.layerOrigin)
                val first = plan.changes.first().position
                val support = loaded(target, origin.x - first.x, origin.y - first.y, origin.z - first.z)
                    ?: throw BuilderUserFailure("buildwand.changed")
                if (!matches(support, after) || !available(target, after)) throw BuilderUserFailure("buildwand.changed")
            }
            else -> Unit
        }
    }

    private fun hit(player: Player) = BuilderSelectionTarget.hit(player, min(maximumRange,
        player.getAttribute(Attribute.BLOCK_INTERACTION_RANGE)?.value ?: if (player.gameMode == GameMode.CREATIVE) 5.0 else 4.5))

    private fun layer(player: Player, origin: Block, face: BlockFace): Layer {
        if (abs(face.modX) + abs(face.modY) + abs(face.modZ) != 1 || !origin.type.isSolid ||
            !safety.isSafeExisting(origin) || BuilderReplaceController.isCoupledMultiBlock(origin.blockData)
        ) throw BuilderUserFailure("buildwand.unsupported")
        val data = blockData(origin)
        val item = BuilderPlacementCost.itemOrNull(data) ?: throw BuilderUserFailure("buildwand.unsupported")
        val limit = if (BuilderGameModePolicy.usesInventory(player.gameMode)) {
            player.inventory.storageContents.sumOf { if (it != null && it.isSimilar(item)) it.amount else 0 } / item.amount
        } else BuilderLayerShape.LIMIT
        if (limit == 0) throw BuilderUserFailure("buildwand.missing")
        val cells = mutableListOf<BuilderBlockPos>()
        BuilderLayerShape.cells(min(maximumChanges, limit)) { (u, v) ->
            val support = when {
                face.modY != 0 -> loaded(origin, u, 0, v)
                face.modX != 0 -> loaded(origin, 0, v, u)
                else -> loaded(origin, u, v, 0)
            } ?: return@cells false
            if (support != origin && !matches(support, data)) return@cells false
            val target = loaded(support, face.modX, face.modY, face.modZ) ?: return@cells false
            if (!available(target, data)) return@cells false
            try {
                host.ensureMutable(player, target, data.material)
            } catch (failure: BuilderUserFailure) {
                if (support == origin) throw failure
                return@cells false
            }
            cells.add(target.position())
            true
        }
        if (cells.isEmpty()) throw BuilderUserFailure("buildwand.blocked")
        return Layer(origin.position(), face, data.asString, cells)
    }

    private fun blockData(block: Block): BlockData =
        host.placementData(block.type).also { BuilderCompatibleBlockState.copy(block.blockData, it) }

    private fun matches(block: Block, data: BlockData) = block.type == data.material &&
        safety.isSafeExisting(block) && blockData(block).asString == data.asString

    private fun available(block: Block, data: BlockData) =
        block.type.isAir && safety.isSafeExisting(block, allowAir = true) && fits(block, data)

    private fun fits(block: Block, data: BlockData): Boolean {
        if (!data.isSupported(block)) return false
        val entities = block.world.getNearbyEntities(BoundingBox.of(block)) {
            it is LivingEntity && (it !is Player || it.gameMode != GameMode.SPECTATOR)
        }
        if (entities.isEmpty()) return true
        val shape = data.getCollisionShape(block.location)
        return entities.none { entity ->
            shape.overlaps(entity.boundingBox.shift(-block.x.toDouble(), -block.y.toDouble(), -block.z.toDouble()))
        }
    }

    private fun loaded(block: Block, dx: Int, dy: Int, dz: Int): Block? {
        val x = block.x + dx
        val y = block.y + dy
        val z = block.z + dz
        val world = block.world
        if (y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(x shr 4, z shr 4)) return null
        return world.getBlockAt(x, y, z)
    }

    private fun Block.position() = BuilderBlockPos(world.uid, x, y, z)
}
