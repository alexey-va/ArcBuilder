package ru.arc.buildertools

import com.google.gson.GsonBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.util.Base64
import java.util.UUID

class BuilderConstructionProjectStoreTest : FunSpec({
    val projectId = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
    val playerId = UUID.fromString("11111111-2222-3333-4444-555555555555")
    val worldId = UUID.fromString("99999999-8888-7777-6666-555555555555")
    val createdAt = 1_800_000_000_000L
    val book = BuilderItemAmount("BBBB", "minecraft:book", 1)
    val stone = BuilderItemAmount("AAAA", "minecraft:stone", 1)
    val change = BuilderBlockChange(
        BuilderBlockPos(worldId, 10, 64, 10),
        "minecraft:air",
        "minecraft:stone",
    )
    val step = BuilderConstructionStep(change, requiredMaterial = stone, output = null)
    val plan = BuilderPlan(
        id = projectId,
        playerId = playerId,
        kind = BuilderPlanKind.BUILD_BOOK,
        changes = listOf(change),
        costs = listOf(book, stone),
        rewards = emptyList(),
        createdAtMillis = createdAt,
        expiresAtMillis = createdAt + 60_000,
    )

    fun prepared() = BuilderConstructionProjectRecord(
        projectId = projectId,
        playerId = playerId,
        playerName = "Builder",
        plan = plan,
        steps = listOf(step),
        bookCost = book,
        state = BuilderConstructionProjectState.PREPARED,
        cursor = 0,
        createdAtMillis = createdAt,
        updatedAtMillis = createdAt,
    ).validated()

    fun bookDebitReceipt() = BuilderResourceMutation(
        amount = book,
        insert = false,
        sources = listOf(
            BuilderResourceInventoryMutation(
                kind = BuilderResourceSourceKind.PLAYER,
                playerId = playerId,
                requireNearProject = false,
                before = listOf(Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))),
                after = listOf(null),
            ),
        ),
    ).validated(playerId)

    fun withReturn(store: BuilderConstructionProjectStore): BuilderConstructionProjectRecord {
        val terrain = change.copy(beforeBlockData = "minecraft:sand")
        val output = BuilderItemAmount("CCCC", "minecraft:sand", 1)
        val initial = store.commit(prepared().copy(
            plan = plan.copy(changes = listOf(terrain), rewards = listOf(output)),
            steps = listOf(step.copy(change = terrain, output = output)),
        ))
        val active = store.transition(initial, initial.activated(createdAt + 1))
        val prepared = store.transition(active, active.worldPrepared(createdAt + 2))
        return store.transition(prepared, prepared.outputPending(output, createdAt + 3))
    }

    test("a displaced block survives a restart and an idempotent terminal commit without any loaded player") {
        val root = Files.createTempDirectory("builder-returns-terminal")
        val store = BuilderConstructionProjectStore(root, 10_000)
        val pending = withReturn(store)
        store.returns.current(playerId) shouldBe null
        val completed = pending.outputDelivered(createdAt + 4)
        store.transition(pending, completed)
        val restarted = BuilderConstructionProjectStore(root, 10_000)
        restarted.loadAll()
        restarted.returns.current(playerId)?.stock shouldBe listOf(pending.pendingOutput)
        restarted.transition(pending, completed) shouldBe completed
        restarted.returns.current(playerId)?.stock shouldBe listOf(pending.pendingOutput)
        restarted.loadOrNull(projectId)?.cursor shouldBe 1
    }

    test("crash before cursor advance with rolled-back terrain keeps a staged deposit out of circulation") {
        val root = Files.createTempDirectory("builder-returns-before-cursor")
        val store = BuilderConstructionProjectStore(root, 10_000)
        val pending = withReturn(store)
        store.returns.stage(pending, createdAt + 5)
        val claim = BuilderReturnClaim(UUID.randomUUID(), listOf(checkNotNull(pending.pendingOutput)))
        val restarted = BuilderConstructionProjectStore(root, 10_000)
        val disk = restarted.loadAll().single()
        restarted.returns.current(playerId)?.count shouldBe 0L
        restarted.returns.current(playerId)?.staged?.get(projectId)?.item shouldBe pending.pendingOutput
        shouldThrow<IllegalArgumentException> { restarted.returns.update(playerId) { it.reserve(claim) } }
        restarted.transition(disk, disk.recoveryRequired(createdAt + 6))
        restarted.returns.expirable(createdAt + BuilderReturnBox.RETENTION_MILLIS + 100, 10, null) shouldBe emptyList()
        restarted.returns.current(playerId)?.stock shouldBe emptyList()
    }

    test("a verified replay of a staged deposit can be withdrawn once and stays settled through restart") {
        val root = Files.createTempDirectory("builder-returns-replay")
        val store = BuilderConstructionProjectStore(root, 10_000)
        val pending = withReturn(store)
        store.returns.stage(pending, createdAt + 5)
        val restarted = BuilderConstructionProjectStore(root, 10_000)
        val disk = restarted.loadAll().single()
        restarted.transition(disk, disk.outputDelivered(createdAt + 6)).cursor shouldBe 1
        val claim = BuilderReturnClaim(UUID.randomUUID(), listOf(checkNotNull(pending.pendingOutput)))
        restarted.returns.current(playerId)?.count shouldBe 1L
        restarted.returns.update(playerId) { it.reserve(claim) }
        restarted.returns.update(playerId) { it.settle(claim.token, delivered = true) }
        restarted.transition(disk, disk.outputDelivered(createdAt + 6))
        restarted.returns.current(playerId)?.count shouldBe 0L
        restarted.returns.current(playerId)?.through?.get(projectId) shouldBe 0
        val final = BuilderConstructionProjectStore(root, 10_000)
        final.loadAll()
        final.returns.current(playerId)?.count shouldBe 0L
        final.returns.current(playerId)?.staged shouldBe emptyMap()
        final.returns.current(playerId)?.through?.get(projectId) shouldBe 0
    }

    test("only the original service can retire exact untouched debits on shutdown") {
        val root = Files.createTempDirectory("builder-stopped-before-book")
        val store = BuilderConstructionProjectStore(root, 10_000)
        val token = UUID.randomUUID()
        val initial = store.commit(prepared().copy(bookDebited = false)
            .activationPrepared(bookDebitReceipt().copy(debitId = token)))
        store.retireUnattempted(mapOf(projectId to UUID.randomUUID()), createdAt + 1)
        store.loadOrNull(projectId) shouldBe initial
        store.retireUnattempted(mapOf(projectId to token), createdAt + 2)
        val result = checkNotNull(BuilderConstructionProjectStore(root, 10_000).loadOrNull(projectId))
        result.state shouldBe BuilderConstructionProjectState.CANCELLED
        result.bookDebited shouldBe false
        result.pendingResourceMutation shouldBe null
    }

    test("a stale fabricated pending step cannot seed a personal chest") {
        val root = Files.createTempDirectory("builder-returns-no-predecessor")
        val store = BuilderConstructionProjectStore(root, 10_000)
        val pending = withReturn(store)
        val stale = pending.copy(updatedAtMillis = createdAt + 9)
        shouldThrow<IllegalArgumentException> { store.transition(stale, stale.outputDelivered(createdAt + 10)) }
        shouldThrow<IllegalArgumentException> { pending.copy(pendingOutput = stone).validated() }
        store.returns.current(playerId) shouldBe null
        store.loadOrNull(projectId) shouldBe pending
    }

    test("store durably resumes a waiting project after restart") {
        val root = Files.createTempDirectory("arc-builder-construction-project-")
        val first = BuilderConstructionProjectStore(root, maxChanges = 10_000)
        val prepared = first.commit(prepared())
        val active = first.transition(prepared, prepared.activated(createdAt + 1))
        val waiting = first.transition(active, active.waitingForMaterials(createdAt + 2))

        val reloaded = BuilderConstructionProjectStore(root, maxChanges = 10_000)
        reloaded.loadAll() shouldBe listOf(waiting)
        reloaded.loadOrNull(projectId) shouldBe waiting
    }

    test("paused project survives restart and can be resumed from the durable record") {
        val root = Files.createTempDirectory("arc-builder-construction-project-paused-")
        val first = BuilderConstructionProjectStore(root, maxChanges = 10_000)
        val prepared = first.commit(prepared())
        val active = first.transition(prepared, prepared.activated(createdAt + 1))
        val paused = first.transition(active, active.paused(createdAt + 2))

        val restarted = BuilderConstructionProjectStore(root, maxChanges = 10_000)
        val reloaded = checkNotNull(restarted.loadOrNull(projectId))
        val resumed = restarted.transition(reloaded, reloaded.resumed(createdAt + 3))

        reloaded shouldBe paused
        resumed.state shouldBe BuilderConstructionProjectState.ACTIVE
        resumed.cursor shouldBe paused.cursor
        BuilderConstructionProjectStore(root, maxChanges = 10_000).loadOrNull(projectId) shouldBe resumed
    }

    test("store makes an already durable transition idempotent and rejects stale predecessors") {
        val root = Files.createTempDirectory("arc-builder-construction-project-idempotent-")
        val store = BuilderConstructionProjectStore(root, maxChanges = 10_000)
        val prepared = store.commit(prepared())
        val active = prepared.activated(createdAt + 1)

        store.transition(prepared, active) shouldBe active
        store.transition(prepared, active) shouldBe active
        shouldThrow<IllegalArgumentException> {
            store.transition(prepared, prepared.cancelled(createdAt + 2))
        }
        shouldThrow<IllegalArgumentException> {
            store.commit(prepared)
        }
    }

    test("store restart preserves the complete pending resource receipt") {
        val root = Files.createTempDirectory("arc-builder-construction-project-receipt-")
        val store = BuilderConstructionProjectStore(root, maxChanges = 10_000)
        val receipt = bookDebitReceipt()
        val prepared = prepared().activationPrepared(receipt)

        val committed = store.commit(prepared)
        val reloaded = BuilderConstructionProjectStore(root, maxChanges = 10_000).loadOrNull(projectId)

        reloaded shouldBe committed
        reloaded?.pendingResourceMutation shouldBe receipt
        reloaded?.pendingResourceMutation?.sources?.single()?.before shouldBe receipt.sources.single().before
        reloaded?.pendingResourceMutation?.sources?.single()?.after shouldBe receipt.sources.single().after
    }

    test("store restart preserves the durable book application time") {
        val root = Files.createTempDirectory("arc-builder-construction-project-cooldown-")
        val store = BuilderConstructionProjectStore(root, maxChanges = 10_000)
        val startedAt = createdAt + 15_000

        store.commit(
            prepared().copy(
                applicationStartedAtMillis = startedAt,
                updatedAtMillis = startedAt,
            ).validated(),
        )

        BuilderConstructionProjectStore(root, maxChanges = 10_000)
            .loadOrNull(projectId)
            ?.applicationStartedAtMillis shouldBe startedAt
    }

    test("store persists completion finalization and makes its retry idempotent") {
        val root = Files.createTempDirectory("arc-builder-construction-finalized-")
        val store = BuilderConstructionProjectStore(root, maxChanges = 10_000)
        val prepared = store.commit(prepared())
        val active = store.transition(prepared, prepared.activated(createdAt + 1))
        val completed = store.transition(active, active.advanced(createdAt + 2))
        val finalized = completed.completionFinalized(createdAt + 3)

        store.transition(completed, finalized) shouldBe finalized
        store.transition(completed, finalized) shouldBe finalized
        BuilderConstructionProjectStore(root, maxChanges = 10_000)
            .loadOrNull(projectId) shouldBe finalized
    }

    test("store restart preserves a reviewed chest loot-table step") {
        val root = Files.createTempDirectory("arc-builder-construction-project-loot-")
        val chestChange = BuilderBlockChange(
            BuilderBlockPos(worldId, 12, 64, 12),
            "minecraft:air",
            "minecraft:chest[facing=north,type=single,waterlogged=false]",
        )
        val chestStep = BuilderConstructionStep(
            change = chestChange,
            requiredMaterial = null,
            output = null,
            lootTableKey = "minecraft:chests/spawn_bonus_chest",
        )
        val chestPlan = plan.copy(changes = listOf(chestChange), costs = listOf(book))
        val project = prepared().copy(
            projectId = chestPlan.id,
            plan = chestPlan,
            steps = listOf(chestStep),
        ).validated()

        BuilderConstructionProjectStore(root, maxChanges = 10_000).commit(project)

        BuilderConstructionProjectStore(root, maxChanges = 10_000)
            .loadOrNull(projectId)
            ?.steps
            ?.single()
            ?.lootTableKey shouldBe "minecraft:chests/spawn_bonus_chest"
    }

    test("store restart preserves the reviewed furniture exception and rejects technical blocks") {
        val root = Files.createTempDirectory("arc-builder-construction-furniture-")
        val furnitureChange = BuilderBlockChange(
            BuilderBlockPos(worldId, 12, 64, 12), "minecraft:air", "minecraft:barrel[facing=north,open=false]",
        )
        val furnitureStep = BuilderConstructionStep(furnitureChange, null, null, systemFurniture = true)
        val furniturePlan = plan.copy(changes = listOf(furnitureChange), costs = listOf(book))
        val project = prepared().copy(plan = furniturePlan, steps = listOf(furnitureStep)).validated()
        BuilderConstructionProjectStore(root, maxChanges = 10_000).commit(project)
        BuilderConstructionProjectStore(root, maxChanges = 10_000)
            .loadOrNull(projectId)?.steps?.single()?.systemFurniture shouldBe true
        io.kotest.assertions.throwables.shouldThrow<IllegalArgumentException> {
            furnitureStep.copy(change = furnitureChange.copy(afterBlockData = "minecraft:command_block")).validated()
        }
    }

    test("legacy project JSON without a title remains compatible while current JSON preserves it") {
        val gson = GsonBuilder().disableHtmlEscaping().create()
        val titled = prepared().copy(
            projectTitle = "Подводный стартовый дом",
            sitePanelFace = BuilderConstructionSitePanelFace.MIN_X,
        ).validated()
        val currentJson = gson.toJsonTree(titled).asJsonObject

        gson.fromJson(currentJson, BuilderConstructionProjectRecord::class.java)
            .validated()
            .projectTitle shouldBe "Подводный стартовый дом"
        gson.fromJson(currentJson, BuilderConstructionProjectRecord::class.java)
            .validated()
            .sitePanelFace shouldBe BuilderConstructionSitePanelFace.MIN_X

        currentJson.remove("projectTitle")
        currentJson.remove("sitePanelFace")
        currentJson.remove("completionFinalizedAtMillis")
        currentJson.remove("applicationStartedAtMillis")
        val legacy = gson.fromJson(currentJson, BuilderConstructionProjectRecord::class.java).validated()

        legacy.projectTitle shouldBe null
        legacy.sitePanelFace shouldBe null
        legacy.completionFinalizedAtMillis shouldBe null
        legacy.applicationStartedAtMillis shouldBe null
        legacy.plan shouldBe titled.plan
        legacy.steps shouldBe titled.steps
    }
})
