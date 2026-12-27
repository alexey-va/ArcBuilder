package ru.arc.buildertools

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.logging.Logger

class BuilderConstructionChunkTicketsTest : FunSpec({
    test("only a live nearby owner renews the hold, even through journal readbacks and cursor progress") {
        val f = TicketFixture()
        val project = f.install(0, 1)
        f.tick(0)
        f.tick(75_000)
        f.adds shouldBe listOf(0 to 0)
        f.dead = true
        f.tick(100_000)
        f.dead = false
        f.near = false
        f.tick(120_000)
        f.near = true
        f.playerWorld = mockk<World>()
        f.tick(130_000)
        f.playerWorld = f.world
        f.online = false
        f.index.install(project.copy(
            state = BuilderConstructionProjectState.WORLD_PREPARED,
            cursor = 1, updatedAtMillis = 185_000, steps = project.steps.map { it.copy() },
        ))
        f.tick(194_999)
        f.removes shouldBe emptyList()
        f.tick(195_000)
        f.removes shouldBe listOf(0 to 0)
        f.tick(300_000)
        f.adds shouldBe listOf(0 to 0)
        f.online = true
        f.tick(300_500)
        f.adds shouldBe listOf(0 to 0, 0 to 0)
        f.tickets.close()
        f.held shouldBe emptySet()
    }

    test("a recovered final delivery with no world waits for the correct world and its owner") {
        val f = TicketFixture()
        val project = f.install(-17, z = -1)
        val pending = project.copy(
            state = BuilderConstructionProjectState.DELIVERING_OUTPUT,
            cursor = project.steps.size,
            pendingOutput = BuilderItemAmount("DDDD", "minecraft:dirt", 1),
        )
        f.index.install(pending)
        f.currentWorld = null
        f.tick(0)
        val unrelatedWorld = mockk<World> { every { uid } returns UUID.randomUUID() }
        f.currentWorld = unrelatedWorld
        f.tick(500)
        f.currentWorld = f.world
        f.online = false
        f.tick(1_000)
        f.adds shouldBe emptyList()
        f.online = true
        f.tick(1_500)
        f.adds shouldBe listOf(-2 to -1)
        f.currentWorld = null
        f.held.clear() // native world unload discards its ticket table
        f.tick(1_501)
        f.currentWorld = f.world
        f.tick(2_000)
        f.adds shouldBe listOf(-2 to -1, -2 to -1)
        f.index.history[project.projectId] shouldBe pending
        val replacement = mockk<World> { every { uid } returns f.world.uid }
        f.currentWorld = replacement
        f.tick(2_001)
        f.tickets.close()
        f.removes shouldBe emptyList()
        verify(exactly = 0) { unrelatedWorld.isChunkLoaded(any<Int>(), any<Int>()) }
        verify(exactly = 0) { replacement.removePluginChunkTicket(any(), any(), any()) }
    }

    test("no missing construction chunk or missing edge of its activation area is loaded") {
        val f = TicketFixture()
        f.install(-1, -16, z = -17)
        f.missing = -1 to -2
        f.tick(0)
        f.missing = -3 to 0
        f.tick(500)
        f.adds shouldBe emptyList()
        f.missing = null
        f.tick(1_000)
        f.tick(2_000)
        f.adds shouldBe listOf(-1 to -2)
        verify(exactly = 0) { f.world.getChunkAt(any<Int>(), any<Int>()) }
        verify(exactly = 0) { f.world.loadChunk(any<Int>(), any<Int>()) }
        f.tickets.close()
    }

    test("shared and borrowed chunks survive another site's pause and independent completion") {
        val f = TicketFixture()
        f.held += 3 to 0
        val first = f.install(0, 48)
        val second = f.install(1)
        val third = f.install(16)
        f.tick(0)
        f.adds shouldBe listOf(0 to 0, 3 to 0, 1 to 0)
        f.index.install(first.copy(state = BuilderConstructionProjectState.PAUSED))
        f.tick(1)
        f.removes shouldBe emptyList()
        f.index.install(second.copy(state = BuilderConstructionProjectState.COMPLETED))
        f.tick(2)
        f.removes shouldBe listOf(0 to 0)
        f.index.install(third.copy(state = BuilderConstructionProjectState.CANCELLED))
        f.tick(3)
        f.removes shouldBe listOf(0 to 0, 1 to 0)
        f.tickets.close()
        f.held shouldBe setOf(3 to 0)
    }

    test("recovery, disabled work, and shutdown release promptly, closed generations stay closed") {
        val f = TicketFixture()
        val project = f.install(0)
        f.tick(0)
        f.index.install(project.copy(state = BuilderConstructionProjectState.RECOVERY_REQUIRED))
        f.tick(1)
        f.held shouldBe emptySet()
        f.index.install(project)
        f.tick(500)
        f.tick(501, enabled = false)
        f.held shouldBe emptySet()
        f.tick(502)
        f.tickets.close()
        f.tickets.close()
        f.tick(1_500)
        f.adds.size shouldBe 3
        f.removes.size shouldBe 3
        f.held shouldBe emptySet()
    }

    test("native attempts and retained chunks are bounded per sample, per project, and globally") {
        val f = TicketFixture()
        repeat(5) { project -> f.install(*IntArray(32) { (project * 32 + it) * 16 }) }
        repeat(15) { sample ->
            val before = f.adds.size
            f.tick(sample * 500L)
            (f.adds.size - before <= 8) shouldBe true
            (f.held.size <= 64) shouldBe true
            (f.held.groupingBy { it.first / 32 }.eachCount().values.all { it <= 16 }) shouldBe true
        }
        f.held.size shouldBe 64
        f.held.map { it.first / 32 }.toSet().size shouldBe 5
        f.tickets.close()
        f.held shouldBe emptySet()
    }

    test("a full site keeps its existing tickets until the next step can be held safely") {
        val f = TicketFixture()
        val project = f.install(*IntArray(32) { it * 16 })
        f.tick(0)
        f.tick(500)
        f.held shouldBe (0..15).map { it to 0 }.toSet()
        f.index.install(project.copy(cursor = 16))
        f.missing = 18 to 2
        f.tick(1_000)
        f.tick(1_500)
        f.removes shouldBe emptyList()
        f.missing = null
        f.tick(2_000)
        f.held shouldBe (1..16).map { it to 0 }.toSet()
        f.removes shouldBe listOf(0 to 0)
        f.tickets.close()
    }

    test("a large plan is sampled in slices, with no rescans or ticket churn between samples") {
        val f = TicketFixture()
        val project = f.install(0)
        var reads = 0
        val steps = object : AbstractList<BuilderConstructionStep>() {
            override val size = 100_000
            override fun get(index: Int): BuilderConstructionStep {
                reads++
                return project.steps.first()
            }
        }
        f.index.install(project.copy(steps = steps))
        f.tick(0)
        (reads in 1..260) shouldBe true
        val initial = reads
        repeat(9) { f.tick(50L * (it + 1)) }
        (reads - initial <= 9) shouldBe true
        f.tick(500)
        (reads < 540) shouldBe true
        f.adds shouldBe listOf(0 to 0)
        f.tickets.close()
    }

    test("one failed ticket does not stall its neighbor or the next refresh, close retries uncertain cleanup") {
        val f = TicketFixture()
        f.install(0, 16)
        f.failedAdd = 0 to 0
        f.tick(0)
        f.tick(500)
        f.held shouldBe setOf(1 to 0)
        verify(exactly = 1) { f.logger.warning(any<String>()) }
        f.failedAdd = null
        f.tick(1_000)
        f.held shouldBe setOf(0 to 0, 1 to 0)
        f.failedRemove = 1 to 0
        f.tick(1_001, enabled = false)
        f.held shouldBe setOf(1 to 0)
        f.failedRemove = null
        f.tickets.close()
        f.held shouldBe emptySet()
    }

    test("off-thread acquisition and release fail before touching the world") {
        val f = TicketFixture()
        f.install(0)
        f.mainThread = false
        shouldThrow<IllegalStateException> { f.tick(0) }
        f.adds shouldBe emptyList()
        f.mainThread = true
        f.tick(1)
        f.mainThread = false
        shouldThrow<IllegalStateException> { f.tickets.close() }
        f.removes shouldBe emptyList()
        f.mainThread = true
        f.tickets.close()
        f.held shouldBe emptySet()
    }
})

private class TicketFixture {
    val index = BuilderConstructionProjectIndex()
    val logger = mockk<Logger>(relaxed = true)
    private val plugin = mockk<Plugin>()
    private val server = mockk<Server>()
    private val worldId = UUID.randomUUID()
    val world = mockk<World>()
    var playerWorld = world
    var currentWorld: World? = world
    private val players = mutableMapOf<UUID, Player>()
    var online = true
    var dead = false
    var near = true
    var mainThread = true
    var missing: Pair<Int, Int>? = null
    var failedAdd: Pair<Int, Int>? = null
    var failedRemove: Pair<Int, Int>? = null
    val held = mutableSetOf<Pair<Int, Int>>()
    val adds = mutableListOf<Pair<Int, Int>>()
    val removes = mutableListOf<Pair<Int, Int>>()
    private var now = 0L
    val tickets = BuilderConstructionChunkTickets(plugin, { _, _ -> near }, { now })

    init {
        every { plugin.server } returns server
        every { plugin.logger } returns logger
        every { server.isPrimaryThread } answers { mainThread }
        every { server.getWorld(worldId) } answers { currentWorld }
        every { server.getPlayer(any<UUID>()) } answers { players[firstArg<UUID>()] }
        every { world.uid } returns worldId
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } answers {
            (firstArg<Int>() to secondArg<Int>()) != missing
        }
        every { world.addPluginChunkTicket(any(), any(), plugin) } answers {
            val chunk = firstArg<Int>() to secondArg<Int>()
            adds += chunk
            check(chunk != failedAdd)
            held.add(chunk)
        }
        every { world.removePluginChunkTicket(any(), any(), plugin) } answers {
            val chunk = firstArg<Int>() to secondArg<Int>()
            removes += chunk
            check(chunk != failedRemove)
            held.remove(chunk)
        }
    }

    fun tick(time: Long, enabled: Boolean = true) {
        now = time
        tickets.tick(index, enabled)
    }

    fun install(vararg x: Int, z: Int = 0): BuilderConstructionProjectRecord {
        val id = UUID.randomUUID()
        val owner = UUID.randomUUID()
        val player = mockk<Player>()
        every { player.uniqueId } returns owner
        every { player.world } answers { playerWorld }
        every { player.isOnline } answers { online }
        every { player.isDead } answers { dead }
        players[owner] = player
        val changes = x.map {
            BuilderBlockChange(BuilderBlockPos(worldId, it, 64, z), "minecraft:air", "minecraft:stone")
        }
        val book = BuilderItemAmount("BBBB", "minecraft:book", 1)
        return BuilderConstructionProjectRecord(
            projectId = id,
            playerId = owner,
            playerName = "Builder",
            plan = BuilderPlan(
                id, owner, BuilderPlanKind.BUILD_BOOK, changes, listOf(book), emptyList(),
                createdAtMillis = 1, expiresAtMillis = 60_001,
            ),
            steps = changes.map { BuilderConstructionStep(it, null, null) },
            bookCost = book,
            state = BuilderConstructionProjectState.ACTIVE,
            cursor = 0,
            createdAtMillis = 1,
            updatedAtMillis = 2,
        ).validated().also(index::install)
    }
}
