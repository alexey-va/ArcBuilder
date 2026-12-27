package ru.arc.buildertools

import net.kyori.adventure.nbt.BinaryTagIO
import net.kyori.adventure.nbt.ByteBinaryTag
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.nbt.ListBinaryTag
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.paper.player.PaperOfflinePlayerData
import ru.arc.paper.playerstate.NativePaperItemStackBinaryCodec
import ru.arc.paper.playerstate.NativePaperPlayerDataPersistence
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** No HuskSync types here. Paper writes one native player file containing both PDC and items. */
internal class BuilderReturnPersistenceLocal(
    plugin: Plugin,
    private val worker: BoundedAsyncExecutor,
) : BuilderReturnPersistenceSession(plugin, null) {
    override fun read(player: Player): UUID? {
        val pdc = player.persistentDataContainer
        if (!pdc.has(KEY)) return null
        val raw = checkNotNull(pdc.get(KEY, PersistentDataType.STRING))
        builderReturnUuid(raw.substringAfter('/', ""))
        return builderReturnUuid(raw.substringBefore('/'))
    }

    override fun save(player: Player, token: UUID): CompletableFuture<Unit> {
        // A fresh attempt id distinguishes a silent save failure from this same token
        // already present in an older .dat. Only the claim id is exposed to the journal.
        val marker = "$token/${UUID.randomUUID()}"
        player.persistentDataContainer.set(KEY, PersistentDataType.STRING, marker)
        val file = PaperOfflinePlayerData.capture(player.server).playerDataDirectory.resolve("${player.uniqueId}.dat")
        val storage = player.inventory.storageContents.map { stack ->
            stack?.takeUnless { it.isEmpty }?.let(NativePaperItemStackBinaryCodec::encodeItem)
        }
        NativePaperPlayerDataPersistence.persist(player)
        return worker.submit { verify(file, marker, storage) }
    }

    internal companion object {
        val KEY = NamespacedKey("arcbuilder", "return_receipt")

        /** 1.21.11 / 26.3 use ItemStack.MAP_CODEC + Slot in Inventory, and ItemStack.CODEC
         * + DataVersion in serializeAsBytes. Compare all storage slots including components. */
        fun verify(file: Path, marker: String, storage: List<ByteArray?>) {
            check(Files.size(file) in 1..PaperOfflinePlayerData.DEFAULT_MAXIMUM_COMPRESSED_BYTES.toLong())
            val reader = BinaryTagIO.reader(PaperOfflinePlayerData.DEFAULT_MAXIMUM_NBT_BYTES.toLong())
            val root = reader.read(file, BinaryTagIO.Compression.GZIP)
            check(root.getCompound("BukkitValues").getString(KEY.toString()) == marker) {
                "Paper construction return has no durable receipt"
            }
            val actual = arrayOfNulls<CompoundBinaryTag>(storage.size)
            val items = checkNotNull(root.get("Inventory") as? ListBinaryTag) { "Missing Paper inventory" }
            for (entry in items) {
                val item = checkNotNull(entry as? CompoundBinaryTag)
                val slot = checkNotNull(item.get("Slot") as? ByteBinaryTag).value().toInt()
                // Legacy armor/offhand entries are outside PlayerInventory.storageContents.
                // Both supported Paper builds now write those items under root.equipment.
                if (slot in 100..103 || slot == -106) continue
                check(slot in actual.indices && actual[slot] == null) { "Invalid Paper inventory slot" }
                actual[slot] = item.remove("Slot")
            }
            storage.forEachIndexed { slot, bytes ->
                val expected = bytes?.let { reader.read(it.inputStream(), BinaryTagIO.Compression.GZIP).remove("DataVersion") }
                check(actual[slot] == expected) { "Paper construction return inventory readback mismatch" }
            }
        }
    }
}
