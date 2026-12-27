package ru.arc.buildertools

import com.google.gson.GsonBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.Container
import org.bukkit.inventory.ItemStack
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class BuilderConstructionResourcesTest : FunSpec({
    fun project(
        playerId: UUID,
        worldId: UUID,
        input: BuilderItemAmount,
        output: BuilderItemAmount? = null,
    ): BuilderConstructionProjectRecord {
        val projectId = UUID.randomUUID()
        val now = 1_800_000_000_000L
        val book = BuilderItemCodec.aggregate(listOf(ItemStack(Material.BOOK))).single()
        val change = BuilderBlockChange(
            BuilderBlockPos(worldId, 0, 64, 0),
            "minecraft:dirt",
            "minecraft:stone",
        )
        val step = BuilderConstructionStep(change, input, output)
        return BuilderConstructionProjectRecord(
            projectId = projectId,
            playerId = playerId,
            playerName = "Builder",
            plan = BuilderPlan(
                id = projectId,
                playerId = playerId,
                kind = BuilderPlanKind.BUILD_BOOK,
                changes = listOf(change),
                costs = listOf(book, input),
                rewards = listOfNotNull(output),
                createdAtMillis = now,
                expiresAtMillis = now + 60_000,
            ),
            steps = listOf(step),
            bookCost = book,
            state = BuilderConstructionProjectState.PREPARED,
            cursor = 0,
            createdAtMillis = now,
            updatedAtMillis = now,
        ).validated()
    }

    fun Container.amount(material: Material): Int = inventory.contents
        .filterNotNull()
        .filter { it.type == material }
        .sumOf(ItemStack::getAmount)

    fun denseContainerPositions(): List<Triple<Int, Int, Int>> = buildList {
        for (y in 60..62) {
            for (z in -4..4) {
                add(Triple(-4, y, z))
            }
        }
    }

    test("foreign claimed chest is never used even when it is next to wilderness construction") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-foreign-container")
            world.getChunkAt(0, 0).load()
            val ownerId = UUID.randomUUID()
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE, 2))).single()
            val project = project(ownerId, world.uid, stone)
            world.getBlockAt(1, 64, 0).type = Material.BARREL
            world.getBlockAt(2, 64, 0).type = Material.CHEST
            val own = world.getBlockAt(1, 64, 0).state as Container
            val foreign = world.getBlockAt(2, 64, 0).state as Container
            own.inventory.addItem(ItemStack(Material.STONE, 1))
            foreign.inventory.addItem(ItemStack(Material.STONE, 64))
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world.takeIf { it.uid == world.uid } },
                onlinePlayerProvider = { null },
                canOpenContainer = { _, block -> block.x != 2 },
            )

            resources.removeInput(ownerId, project, stone) shouldBe false
            own.amount(Material.STONE) shouldBe 1
            foreign.amount(Material.STONE) shouldBe 64

            own.inventory.addItem(ItemStack(Material.STONE, 1))
            resources.removeInput(ownerId, project, stone) shouldBe true
            own.amount(Material.STONE) shouldBe 0
            foreign.amount(Material.STONE) shouldBe 64
        }
    }

    test("wilderness chest is usable and access is checked again before mutation") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-wilderness-container")
            world.getChunkAt(0, 0).load()
            val ownerId = UUID.randomUUID()
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val project = project(ownerId, world.uid, stone)
            world.getBlockAt(1, 64, 0).type = Material.BARREL
            val container = world.getBlockAt(1, 64, 0).state as Container
            container.inventory.addItem(ItemStack(Material.STONE))
            var accessChecks = 0
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { null },
                canOpenContainer = { _, _ -> (++accessChecks) <= 1 },
            )

            resources.removeInput(ownerId, project, stone) shouldBe false
            container.amount(Material.STONE) shouldBe 1
            accessChecks shouldBe 2
        }
    }

    test("bounds follow the exact step list and are released with the project") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-bounds")
            val owner = paper.server.addPlayer()
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val original = project(owner.uniqueId, world.uid, stone)
            var reads = 0
            fun counted(step: BuilderConstructionStep) = object : AbstractList<BuilderConstructionStep>() {
                override val size = 1
                override fun get(index: Int): BuilderConstructionStep {
                    check(index == 0)
                    reads++
                    return step
                }
            }
            val step = original.steps.single()
            val source = original.copy(steps = counted(step))
            val resources = BuilderConstructionResources(4, 48.0, { world }, { owner }, { _, _ -> true },
                maxContainerProbesPerCall = 1)
            owner.teleport(Location(world, 49.0, 64.0, 0.0))
            repeat(3) { index ->
                val next = source.copy(updatedAtMillis = source.updatedAtMillis + index)
                checkNotNull(resources.prepareOutput(owner.uniqueId, next, stone))
            }
            reads shouldBe 1
            owner.teleport(Location(world, 49.01, 64.0, 0.0))
            resources.prepareOutput(owner.uniqueId, source, stone) shouldBe null
            reads shouldBe 1

            val replacement = source.copy(steps = counted(step))
            resources.prepareInput(owner.uniqueId, replacement, stone) shouldBe null
            reads shouldBe 2
            resources.forget(source.projectId)
            resources.prepareOutput(owner.uniqueId, replacement, stone) shouldBe null
            reads shouldBe 3

            val other = step.copy(change = step.change.copy(position = step.change.position.copy(worldId = UUID.randomUUID())))
            shouldThrow<IllegalArgumentException> {
                resources.prepareOutput(owner.uniqueId, source.copy(steps = listOf(step, other)), stone)
            }
        }
    }

    test("an unloaded container chunk is retried at the very next scan coordinate") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-chunk-retry")
            val ownerId = UUID.randomUUID()
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val project = project(ownerId, world.uid, stone)
            val visited = mutableListOf<Triple<Int, Int, Int>>()
            val resources = BuilderConstructionResources(4, 48.0, { world }, { null }, { _, _ -> true },
                maxContainerProbesPerCall = 2,
                blockProvider = { source, x, y, z ->
                    visited += Triple(x, y, z)
                    source.getBlockAt(x, y, z)
                })
            world.isChunkLoaded(-1, -1) shouldBe false
            resources.prepareOutput(ownerId, project, stone) shouldBe null
            visited.size shouldBe 0
            world.isChunkLoaded(-1, -1) shouldBe false
            world.getChunkAt(-1, -1).load()
            resources.prepareOutput(ownerId, project, stone) shouldBe null
            visited shouldBe listOf(Triple(-4, 60, -2), Triple(-4, 60, -1))
        }
    }

    test("container discovery advances incrementally without exceeding the configured scan budget") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-bounded-container-scan")
            world.getChunkAt(-1, -1).load()
            val ownerId = UUID.randomUUID()
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val project = project(ownerId, world.uid, stone)
            world.getBlockAt(-4, 60, -3).type = Material.BARREL
            val container = world.getBlockAt(-4, 60, -3).state as Container
            container.inventory.addItem(ItemStack(Material.STONE))
            var blockLookups = 0
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { null },
                canOpenContainer = { _, _ -> true },
                maxContainerProbesPerCall = 1,
                blockProvider = { sourceWorld, x, y, z ->
                    blockLookups += 1
                    sourceWorld.getBlockAt(x, y, z)
                },
            )

            resources.removeInput(ownerId, project, stone) shouldBe false
            blockLookups shouldBe 1
            container.amount(Material.STONE) shouldBe 1

            resources.removeInput(ownerId, project, stone) shouldBe true
            container.amount(Material.STONE) shouldBe 0
        }
    }

    test("dense container scans retain only the configured cache budget") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-capped-container-cache")
            world.getChunkAt(-1, -1).load()
            world.getChunkAt(-1, 0).load()
            val ownerId = UUID.randomUUID()
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val dirt = BuilderItemCodec.aggregate(listOf(ItemStack(Material.DIRT))).single()
            val project = project(ownerId, world.uid, stone)
            val densePositions = denseContainerPositions().take(20)
            densePositions.forEach { (x, y, z) -> world.getBlockAt(x, y, z).type = Material.BARREL }
            var blockLookups = 0
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { null },
                canOpenContainer = { _, _ -> true },
                maxContainerProbesPerCall = 1,
                maxCachedContainersPerProject = 4,
                maxResolvedContainersPerCall = 4,
                blockProvider = { sourceWorld, x, y, z ->
                    blockLookups += 1
                    sourceWorld.getBlockAt(x, y, z)
                },
            )

            repeat(densePositions.size) { resources.removeInput(ownerId, project, stone) shouldBe false }
            blockLookups = 0

            resources.storeOutput(ownerId, project, dirt) shouldBe true

            (blockLookups <= 13) shouldBe true
        }
    }

    test("dense container scans resolve only the configured cached-source slice per call") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-capped-container-resolution")
            world.getChunkAt(-1, -1).load()
            world.getChunkAt(-1, 0).load()
            val ownerId = UUID.randomUUID()
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val dirt = BuilderItemCodec.aggregate(listOf(ItemStack(Material.DIRT))).single()
            val project = project(ownerId, world.uid, stone)
            val densePositions = denseContainerPositions().take(20)
            densePositions.forEach { (x, y, z) -> world.getBlockAt(x, y, z).type = Material.BARREL }
            var blockLookups = 0
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { null },
                canOpenContainer = { _, _ -> true },
                maxContainerProbesPerCall = 1,
                maxCachedContainersPerProject = 20,
                maxResolvedContainersPerCall = 2,
                blockProvider = { sourceWorld, x, y, z ->
                    blockLookups += 1
                    sourceWorld.getBlockAt(x, y, z)
                },
            )

            repeat(densePositions.size) { resources.removeInput(ownerId, project, stone) shouldBe false }
            blockLookups = 0

            resources.storeOutput(ownerId, project, dirt) shouldBe true

            (blockLookups <= 9) shouldBe true
            densePositions.sumOf { (x, y, z) ->
                (world.getBlockAt(x, y, z).state as Container).amount(Material.DIRT)
            } shouldBe 1
        }
    }

    test("nearby player inventory supplies input first while container receives output first") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-resource-order")
            world.getChunkAt(0, 0).load()
            val player = paper.server.addPlayer("Builder")
            player.teleport(Location(world, 0.5, 64.0, 2.5))
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val dirt = BuilderItemCodec.aggregate(listOf(ItemStack(Material.DIRT))).single()
            val project = project(player.uniqueId, world.uid, stone, dirt)
            world.getBlockAt(1, 64, 0).type = Material.BARREL
            val container = world.getBlockAt(1, 64, 0).state as Container
            container.inventory.addItem(ItemStack(Material.STONE))
            player.inventory.addItem(ItemStack(Material.STONE))
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { player },
                canOpenContainer = { _, _ -> true },
            )

            resources.removeInput(player.uniqueId, project, stone) shouldBe true
            player.inventory.all(Material.STONE).values.sumOf(ItemStack::getAmount) shouldBe 0
            container.amount(Material.STONE) shouldBe 1

            resources.storeOutput(player.uniqueId, project, dirt) shouldBe true
            container.amount(Material.DIRT) shouldBe 1
            player.inventory.all(Material.DIRT).values.sumOf(ItemStack::getAmount) shouldBe 0
        }
    }

    test("creative owner receives recovered blocks in an empty inventory when no container exists") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-creative-output")
            world.getChunkAt(0, 0).load()
            val player = paper.server.addPlayer("CreativeOutputOwner").also {
                it.gameMode = GameMode.CREATIVE
                it.teleport(Location(world, 0.5, 64.0, 1.5))
            }
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val andesite = BuilderItemCodec.aggregate(listOf(ItemStack(Material.ANDESITE))).single()
            val project = project(player.uniqueId, world.uid, stone, andesite)
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { player },
                canOpenContainer = { _, _ -> true },
            )

            resources.storeOutput(player.uniqueId, project, andesite) shouldBe true

            player.inventory.all(Material.ANDESITE).values.sumOf(ItemStack::getAmount) shouldBe 1
        }
    }

    test("durable player debit receipt is write-ahead and replaying it never charges twice") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-idempotent-player-debit")
            world.getChunkAt(0, 0).load()
            val player = paper.server.addPlayer("ReceiptOwner")
            player.teleport(Location(world, 0.5, 64.0, 1.5))
            player.inventory.addItem(ItemStack(Material.STONE))
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val project = project(player.uniqueId, world.uid, stone)
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { player },
                canOpenContainer = { _, _ -> true },
            )

            val receipt = checkNotNull(resources.prepareInput(player.uniqueId, project, stone))
            player.inventory.all(Material.STONE).values.sumOf(ItemStack::getAmount) shouldBe 1

            resources.reconcile(project, receipt) shouldBe BuilderResourceMutationResult.APPLIED
            player.inventory.all(Material.STONE).values.sumOf(ItemStack::getAmount) shouldBe 0
            resources.reconcile(project, receipt) shouldBe BuilderResourceMutationResult.APPLIED
            player.inventory.all(Material.STONE).values.sumOf(ItemStack::getAmount) shouldBe 0
        }
    }

    test("durable output receipt inserts once and recognizes its exact after snapshot on replay") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-idempotent-output")
            world.getChunkAt(0, 0).load()
            val ownerId = UUID.randomUUID()
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val dirt = BuilderItemCodec.aggregate(listOf(ItemStack(Material.DIRT))).single()
            val project = project(ownerId, world.uid, stone, dirt)
            world.getBlockAt(1, 64, 0).type = Material.BARREL
            val container = world.getBlockAt(1, 64, 0).state as Container
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { null },
                canOpenContainer = { _, _ -> true },
            )

            val receipt = checkNotNull(resources.prepareOutput(ownerId, project, dirt))
            container.amount(Material.DIRT) shouldBe 0
            resources.reconcile(project, receipt) shouldBe BuilderResourceMutationResult.APPLIED
            container.amount(Material.DIRT) shouldBe 1
            resources.reconcile(project, receipt) shouldBe BuilderResourceMutationResult.APPLIED
            container.amount(Material.DIRT) shouldBe 1
        }
    }

    test("stale receipt never overwrites inventory changes made before its first application") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-stale-receipt")
            world.getChunkAt(0, 0).load()
            val player = paper.server.addPlayer("ReceiptDrift")
            player.teleport(Location(world, 0.5, 64.0, 1.5))
            player.inventory.addItem(ItemStack(Material.STONE))
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val project = project(player.uniqueId, world.uid, stone)
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { player },
                canOpenContainer = { _, _ -> true },
            )
            val receipt = checkNotNull(resources.prepareInput(player.uniqueId, project, stone))
            player.inventory.clear()
            player.inventory.addItem(ItemStack(Material.DIRT, 3))

            resources.reconcile(project, receipt) shouldBe BuilderResourceMutationResult.STALE
            player.inventory.all(Material.DIRT).values.sumOf(ItemStack::getAmount) shouldBe 3
            player.inventory.all(Material.STONE).values.sumOf(ItemStack::getAmount) shouldBe 0
        }
    }

    test("access revocation after planning conflicts without touching the protected container") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-receipt-access-revoked")
            world.getChunkAt(0, 0).load()
            val ownerId = UUID.randomUUID()
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val project = project(ownerId, world.uid, stone)
            world.getBlockAt(1, 64, 0).type = Material.BARREL
            val container = world.getBlockAt(1, 64, 0).state as Container
            container.inventory.addItem(ItemStack(Material.STONE))
            var allowed = true
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { null },
                canOpenContainer = { _, _ -> allowed },
            )

            val receipt = checkNotNull(resources.prepareInput(ownerId, project, stone))
            allowed = false

            resources.reconcile(project, receipt) shouldBe BuilderResourceMutationResult.CONFLICT
            container.amount(Material.STONE) shouldBe 1
        }
    }

    test("dropping the last book or material during preparation is never mistaken for a successful debit") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-exact-drop")
            val player = paper.server.addPlayer("DroppedBook")
            player.teleport(Location(world, 0.5, 64.0, 1.5))
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val record = project(player.uniqueId, world.uid, stone)
            val resources = BuilderConstructionResources(4, 48.0, { world }, { player }, { _, _ -> true })
            player.inventory.setItem(0, ItemStack(Material.BOOK))
            val bookReceipt = checkNotNull(resources.preparePlayerDebit(player.uniqueId, record, record.bookCost))
            player.inventory.setItem(0, null)
            resources.reconcile(record, bookReceipt) shouldBe BuilderResourceMutationResult.STALE
            player.inventory.setItem(0, ItemStack(Material.STONE))
            val receipt = checkNotNull(resources.prepareInput(player.uniqueId, record, stone))
            player.inventory.setItem(0, null)
            resources.reconcile(record, receipt) shouldBe BuilderResourceMutationResult.STALE
            player.inventory.isEmpty shouldBe true
        }
    }

    test("interruption invalidates even an identical inventory restored on reconnect and permits a new plan") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-new-session")
            val player = paper.server.addPlayer("NewSession")
            player.teleport(Location(world, 0.5, 64.0, 1.5))
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val record = project(player.uniqueId, world.uid, stone)
            var synced = false
            val resources = BuilderConstructionResources(4, 48.0, { world }, { player }, { _, _ -> true },
                playerReady = { synced })
            player.inventory.setItem(0, ItemStack(Material.BOOK))
            resources.preparePlayerDebit(player.uniqueId, record, record.bookCost) shouldBe null
            synced = true
            val initial = record.copy(bookDebited = false).activationPrepared(
                checkNotNull(resources.preparePlayerDebit(player.uniqueId, record, record.bookCost)),
            )
            resources.interrupt(player.uniqueId)
            val cancelled = checkNotNull(resources.interruptedTarget(initial, record.updatedAtMillis + 1))
            cancelled.state shouldBe BuilderConstructionProjectState.CANCELLED
            cancelled.bookDebited shouldBe false
            player.inventory.getItem(0)?.type shouldBe Material.BOOK
            resources.forget(initial.projectId)
            val active = record.activated(record.updatedAtMillis + 2)
            player.inventory.setItem(0, ItemStack(Material.STONE))
            val debit = checkNotNull(resources.prepareInput(player.uniqueId, active, stone))
            val pending = active.inputPrepared(debit, active.updatedAtMillis + 1)
            resources.interrupt(player.uniqueId)
            resources.reconcile(pending, debit) shouldBe BuilderResourceMutationResult.STALE
            val waiting = checkNotNull(resources.interruptedTarget(pending, pending.updatedAtMillis + 1))
            waiting.state shouldBe BuilderConstructionProjectState.WAITING_MATERIALS
            resources.committed(waiting)
            player.inventory.getItem(0)?.type shouldBe Material.STONE
            resources.removeInput(player.uniqueId, waiting, stone) shouldBe true
            player.inventory.isEmpty shouldBe true
            resources.interrupt(player.uniqueId)
            resources.interruptedTarget(pending, pending.updatedAtMillis + 2) shouldBe null
        }
    }

    test("a new service cannot infer an attempted debit from either inventory image after a crash") {
        withResourcePaper { paper ->
            val world = paper.addSimpleWorld("construction-receipt-json-replay")
            world.getChunkAt(0, 0).load()
            val player = paper.server.addPlayer("ReceiptReplay")
            player.teleport(Location(world, 0.5, 64.0, 1.5))
            player.inventory.addItem(ItemStack(Material.STONE))
            val stone = BuilderItemCodec.aggregate(listOf(ItemStack(Material.STONE))).single()
            val project = project(player.uniqueId, world.uid, stone).activated(1_800_000_000_001L)
            val resources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { player },
                canOpenContainer = { _, _ -> true },
            )

            val receipt = checkNotNull(resources.prepareInput(player.uniqueId, project, stone))
            val pending = project.inputPrepared(receipt, 1_800_000_000_002L)
            val reloaded = GsonBuilder().create()
                .fromJson(GsonBuilder().create().toJson(pending), BuilderConstructionProjectRecord::class.java)
                .validated()

            resources.reconcile(project, receipt) shouldBe BuilderResourceMutationResult.APPLIED
            val restartedResources = BuilderConstructionResources(
                containerRadius = 4,
                onlineRange = 48.0,
                worldProvider = { world },
                onlinePlayerProvider = { player },
                canOpenContainer = { _, _ -> true },
            )
            val saved = checkNotNull(reloaded.pendingResourceMutation)
            // Both the old format and a new debit whose session was lost are ambiguous.
            for (recorded in listOf(saved, saved.copy(debitId = null))) {
                restartedResources.reconcile(reloaded.copy(pendingResourceMutation = recorded), recorded) shouldBe
                    BuilderResourceMutationResult.CONFLICT
            }
            player.inventory.all(Material.STONE).values.sumOf(ItemStack::getAmount) shouldBe 0
            player.inventory.setItem(0, ItemStack(Material.STONE))
            for (recorded in listOf(saved, saved.copy(debitId = null))) {
                restartedResources.reconcile(reloaded.copy(pendingResourceMutation = recorded), recorded) shouldBe
                    BuilderResourceMutationResult.CONFLICT
            }
            resources.reconcile(project, receipt) shouldBe BuilderResourceMutationResult.CONFLICT
            player.inventory.getItem(0)?.amount shouldBe 1
        }
    }

})

private fun <T> withResourcePaper(block: (MockBukkitTestRuntime) -> T): T =
    failOnUnsupportedMockBukkitOperation { MockBukkitTestRuntime.open().use(block) }
