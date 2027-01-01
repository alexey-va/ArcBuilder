package ru.arc.buildertools

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.PacketEventsAPI
import com.github.retrooper.packetevents.injector.ChannelInjector
import com.github.retrooper.packetevents.manager.player.PlayerManager
import com.github.retrooper.packetevents.manager.server.ServerManager
import com.github.retrooper.packetevents.manager.server.ServerVersion
import com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Server
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState
import com.github.retrooper.packetevents.util.Vector3f
import com.github.retrooper.packetevents.wrapper.PacketWrapper
import io.github.retrooper.packetevents.impl.netty.NettyManagerImpl
import io.github.retrooper.packetevents.manager.protocol.ProtocolManagerImpl
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.netty.buffer.ByteBuf
import io.netty.channel.WriteBufferWaterMark
import io.netty.channel.embedded.EmbeddedChannel
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.data.BlockData
import org.bukkit.entity.BlockDisplay
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import ru.arc.autobuild.BuildBookCodec
import ru.arc.autobuild.BuildBookData
import ru.arc.autobuild.BuildBookPreviewAdjustment
import ru.arc.autobuild.BuildBookPreviewMove
import ru.arc.autobuild.BuildBookTransform
import ru.arc.autobuild.Building
import ru.arc.autobuild.BuildingManager
import ru.arc.autobuild.ConstructionSite
import ru.arc.autobuild.schematicTestSnapshot
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.api.ArcSchematicBlock
import ru.arc.paper.api.ArcSchematicLibrary
import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.api.ArcSchematicSnapshot
import ru.arc.paper.api.ArcSchematicTransform
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.arc.paper.testing.loadPlugin
import ru.ruscrafting.builder.paper.ArcBuilderPlugin
import java.util.concurrent.CompletableFuture
import java.util.function.LongPredicate
import kotlin.math.abs

class BuilderBookPreviewTrafficTest : FunSpec({
    val previousApi = PacketEvents.getAPI()
    beforeSpec { PacketEvents.setAPI(BookCodecApi()) }
    afterSpec { PacketEvents.setAPI(previousApi) }

    test("moving and rotating a held book delivers the full house and retires every display") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.loadPlugin<ArcBuilderPlugin>()
                installArcVisualPacketBudgetFixture(paper.createSimplePlugin("BookTrafficTest"))
                BuilderToolsModule.shutdown()
                val world = paper.addSimpleWorld("book-traffic")
                val player = paper.addPlayer("BookOwner")
                player.teleport(Location(world, 8.0, 80.0, -6.0, 180f, 0f))
                for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
                val book = BuildBookData("cottage.schem", "Дом", BuildBookTransform(offsetX = 1, offsetZ = -2))
                player.inventory.setItemInMainHand(ItemStack(Material.BOOK).also { BuildBookCodec.write(it, book) })
                val building = cottage(book.buildingId)
                val messages = BuilderToolsConfiguration.current(plugin.dataPath).messages
                val scheduler = TestTaskScheduler()
                val channel = EmbeddedChannel()
                channel.config().writeBufferWaterMark = WriteBufferWaterMark(1 shl 20, 2 shl 20)
                val bookTicks = BuilderBookPreviewTicks()
                val connection = BuilderPacketAttachment(channel, PaperBuilderPreviewPacketGateway(plugin), plugin.logger,
                    bookTicks = bookTicks)
                val packets = object : BuilderPreviewPacketTransport {
                    var next = 100_000
                    override fun nextEntityId(world: World) = next++
                    override fun blockStateId(blockData: BlockData) = stateId(blockData.material.key.toString())
                    override fun connection(player: Player) = connection
                    override fun targetConnection(player: Player): BuilderPreviewConnection? = null
                    override fun closeAsync() = connection.closeAsync()
                }
                val client = BookClient()
                fun settle() {
                    repeat(256) {
                        if (scheduler.pendingCount() == 0) {
                            channel.runPendingTasks()
                            client.receive(channel)
                            if (!bookTicks.hasPending()) return
                            bookTicks.advance()
                            return@repeat
                        }
                        scheduler.executeImmediate()
                        if (scheduler.pendingCount() > 0) scheduler.tick()
                    }
                    error("Book preview did not settle")
                }
                try {
                    LifecycleTaskScope(scheduler = scheduler).use { tasks ->
                        BuilderBlockDisplayRenderer(plugin, 4096, 1f, true, 64.0, 20L, messages, tasks,
                            packets = packets, chunkVisibility = { LongPredicate { true } },
                            worldBookControlsEnabled = true).use { renderer ->
                            BuildingManager.installPreviewBridge(renderer, runSync = { it() })
                            val site = BuildingManager.openPreview(player, Location(world, 8.0, 80.0, 8.0),
                                book, Long.MAX_VALUE, 16, building)
                            renderer.bookPlacementPending(site) shouldBe true
                            settle()
                            renderer.bookPlacementPending(site) shouldBe false
                            client.checkHouse(site)
                            client.report("open").spawns shouldBe 534
                            scheduler.tick(60)
                            settle()
                            client.report("idle").bytes shouldBe 0
                            fun adjust(change: BuildBookPreviewAdjustment) {
                                check(BuildingManager.adjustPendingPlacement(player, change, 1L) === site)
                                settle()
                                client.checkHouse(site)
                            }
                            for (move in listOf(BuildBookPreviewMove.RIGHT, BuildBookPreviewMove.AWAY,
                                BuildBookPreviewMove.LEFT, BuildBookPreviewMove.TOWARD)) {
                                repeat(5) { adjust(BuildBookPreviewAdjustment.Move(move)) }
                            }
                            // Same house on 1.0.133: 10,440 packets and 808,650 bytes for 20 moves.
                            val moves = client.report("20 moves")
                            moves.packets shouldBeLessThan 7_000
                            moves.bytes shouldBeLessThan 450_000
                            repeat(4) { adjust(BuildBookPreviewAdjustment.Rotate(90)) }
                            // Four quarter turns previously sent 3,060 packets and 237,156 bytes.
                            val turns = client.report("4 turns")
                            turns.packets shouldBeLessThan 2_000
                            turns.bytes shouldBeLessThan 130_000
                            BuildingManager.closePreview(player.uniqueId) shouldBe true
                            scheduler.tick(40)
                            settle()
                            client.report("close").packets shouldBe 1
                            client.visible.size shouldBe 0
                            world.entities.filterIsInstance<BlockDisplay>().size shouldBe 0
                        }
                    }
                } finally {
                    BuildingManager.closePreview(player.uniqueId)
                    BuildingManager.installPreviewBridge(null)
                    channel.finishAndReleaseAll()
                }
            }
        }
    }
})

/** Snapshot provider only. Placement, visibility, reconciliation and encoding use the production path. */
private fun cottage(id: String): Building {
    val views = List(4) { turns ->
        val blocks = buildList {
            for (y in 0..10) for (x in -6..6) for (z in -5..5) {
                val material = when {
                    y == 0 -> "stone_bricks"
                    y == 10 - abs(z) -> "spruce_planks"
                    y > 10 - abs(z) -> "air"
                    abs(x) == 6 && abs(z) == 5 -> "oak_log"
                    z == -5 && x == 2 && y <= 2 -> "air"
                    abs(x) != 6 && abs(z) != 5 -> "air"
                    y in 2..3 && (x + z) % 4 == 0 -> "glass"
                    else -> "oak_planks"
                }
                var point = ArcSchematicPoint(x, y, z)
                repeat(turns) { point = ArcSchematicPoint(-point.z, y, point.x) }
                add(ArcSchematicBlock(point, "minecraft:${material}", material == "air", false))
            }
        }
        val indexed = blocks.associateBy { it.position }
        object : ArcSchematicSnapshot by schematicTestSnapshot(blocks) {
            override fun blockAt(x: Int, y: Int, z: Int) = indexed.getValue(ArcSchematicPoint(x, y, z))
        }
    }
    val library = mockk<ArcSchematicLibrary>()
    every { library.transform(views.first(), any()) } answers {
        CompletableFuture.completedFuture(views[secondArg<ArcSchematicTransform>().quarterTurns])
    }
    return Building(id, views.first(), library)
}

private val bookProtocol = ServerVersion.V_26_3
private fun stateId(state: String) = WrappedBlockState.getByString(bookProtocol.toClientVersion(), state).globalId
private data class Traffic(var bytes: Int = 0, var spawns: Int = 0, var teleports: Int = 0,
    var metadata: Int = 0, var destroys: Int = 0, var removed: Int = 0) {
    val packets: Int get() = spawns + teleports + metadata + destroys
}

/** Read the real outbound PacketEvents buffers, before compression and protocol framing. */
private class BookClient {
    data class Part(val edge: BuilderDisplayEdge, val state: Int = 0, val glow: Int = -1)
    val visible = mutableMapOf<Int, Part>()
    private var traffic = Traffic()

    fun receive(channel: EmbeddedChannel) {
        while (true) {
            val buffer = channel.readOutbound<ByteBuf>() ?: break
            try {
                traffic.bytes += buffer.readableBytes()
                val packet = PacketWrapper.createUniversalPacketWrapper(buffer, bookProtocol)
                fun position() = BuilderDisplayEdge(packet.readDouble(), packet.readDouble(), packet.readDouble(), 1f, 1f, 1f)
                when (val type = Server.getById(bookProtocol.toClientVersion(), packet.readVarInt())) {
                    Server.SPAWN_ENTITY -> {
                        traffic.spawns++
                        val id = packet.readVarInt()
                        packet.readUUID()
                        packet.readVarInt()
                        check(visible.put(id, Part(position())) == null)
                    }
                    Server.ENTITY_TELEPORT -> {
                        traffic.teleports++
                        val id = packet.readVarInt()
                        val old = visible.getValue(id)
                        val next = position()
                        // Eviction of an old chunk must never invalidate a delayed book move.
                        (kotlin.math.floor(next.x / 16) == kotlin.math.floor(old.edge.x / 16) &&
                            kotlin.math.floor(next.z / 16) == kotlin.math.floor(old.edge.z / 16)) shouldBe true
                        visible[id] = old.copy(edge = old.edge.copy(x = next.x, y = next.y, z = next.z))
                    }
                    Server.ENTITY_METADATA -> {
                        traffic.metadata++
                        val id = packet.readVarInt()
                        var part = visible.getValue(id)
                        for (entry in packet.readEntityMetadata()) {
                            when (entry.index) {
                                0 -> entry.value shouldBe 0x40.toByte()
                                12 -> (entry.value as Vector3f).let {
                                    part = part.copy(edge = part.edge.copy(scaleX = it.x, scaleY = it.y, scaleZ = it.z))
                                }
                                22 -> part = part.copy(glow = entry.value as Int)
                                23 -> part = part.copy(state = entry.value as Int)
                            }
                        }
                        visible[id] = part
                    }
                    Server.DESTROY_ENTITIES -> {
                        traffic.destroys++
                        packet.readVarIntArray().forEach { check(visible.remove(it) != null); traffic.removed++ }
                    }
                    else -> error("Unexpected book packet $type")
                }
            } finally {
                buffer.release()
            }
        }
    }

    fun checkHouse(site: ConstructionSite) {
        val blocks = checkNotNull(site.view).blocks().filterNot { it.isAir }
        val base = site.adjustedCenter
        val positions = blocks.map { (point) ->
            BuilderBlockPos(site.world.uid, base.blockX + point.x, base.blockY + point.y, base.blockZ + point.z)
        }
        val transform = checkNotNull(BuilderPreviewSurface.transform(BuilderDisplayGeometry.blockTransform(1f), false, false))
        val offset = transform.offset.toDouble()
        val scale = transform.scale
        val expected = positions.mapIndexed { i, p ->
            Part(BuilderDisplayEdge(p.x + offset, p.y + offset, p.z + offset, scale, scale, scale),
                stateId(blocks[i].blockData), 0xffb142)
        }.toMutableList()
        val anchor = site.centerBlock
        val origin = BuilderBlockPos(site.world.uid, anchor.blockX, anchor.blockY, anchor.blockZ)
        expected += BuilderDisplayGeometry.bounds(positions).map { Part(it, stateId("minecraft:orange_stained_glass"), 0xffb142) }
        expected += BuilderDisplayGeometry.originMarker(origin).map { Part(it, stateId("minecraft:lime_concrete"), 0x00ff00) }
        visible.size shouldBe expected.size
        visible.values.toSet() shouldBe expected.toSet()
    }

    fun report(phase: String): Traffic = traffic.also {
        println("Builder Book $phase: $it, visible=${visible.size}")
        traffic = Traffic()
    }
}

private class BookCodecApi : PacketEventsAPI<Any>() {
    private val server = ServerManager { bookProtocol }
    private val netty = NettyManagerImpl()
    private val protocol = ProtocolManagerImpl()
    private val injector = mockk<ChannelInjector> { every { isProxy } returns false }
    override fun getServerManager() = server
    override fun getNettyManager() = netty
    override fun getProtocolManager() = protocol
    override fun getInjector() = injector
    override fun getPlugin(): Any = this
    override fun getPlayerManager(): PlayerManager = error("No live player manager")
    override fun load() = Unit
    override fun init() = Unit
    override fun terminate() = Unit
    override fun isLoaded() = true
    override fun isInitialized() = true
    override fun isTerminated() = false
}
