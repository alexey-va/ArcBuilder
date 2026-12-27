package ru.arc.buildertools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class BuilderConstructionProjectControllerTest : FunSpec({
    val projectId = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
    val playerId = UUID.fromString("11111111-2222-3333-4444-555555555555")
    val worldId = UUID.fromString("99999999-8888-7777-6666-555555555555")
    val createdAt = 1_800_000_000_000L
    val book = BuilderItemAmount("BBBB", "minecraft:book", 1)
    val stone = BuilderItemAmount("AAAA", "minecraft:stone", 1)
    val dirt = BuilderItemAmount("DDDD", "minecraft:dirt", 1)
    val change = BuilderBlockChange(
        BuilderBlockPos(worldId, 10, 64, 10),
        "minecraft:dirt",
        "minecraft:stone",
    )
    val step = BuilderConstructionStep(change, requiredMaterial = stone, output = dirt)
    val plan = BuilderPlan(
        id = projectId,
        playerId = playerId,
        kind = BuilderPlanKind.BUILD_BOOK,
        changes = listOf(change),
        costs = listOf(book, stone),
        rewards = listOf(dirt),
        createdAtMillis = createdAt,
        expiresAtMillis = createdAt + 60_000,
    )

    fun active() = BuilderConstructionProjectRecord(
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
    ).validated().activated(createdAt + 1)

    fun pureProject(stepCount: Int): BuilderConstructionProjectRecord {
        val changes = (0 until stepCount).map { index ->
            BuilderBlockChange(
                BuilderBlockPos(worldId, 20 + index, 64, 20),
                "minecraft:dirt",
                "minecraft:stone",
            )
        }
        val purePlan = plan.copy(changes = changes, costs = listOf(book), rewards = emptyList())
        return BuilderConstructionProjectRecord(
            projectId = projectId,
            playerId = playerId,
            playerName = "Builder",
            plan = purePlan,
            steps = changes.map { BuilderConstructionStep(it, requiredMaterial = null, output = null) },
            bookCost = book,
            state = BuilderConstructionProjectState.ACTIVE,
            cursor = 0,
            createdAtMillis = createdAt,
            updatedAtMillis = createdAt + 1,
        ).validated()
    }

    fun mutation(
        amount: BuilderItemAmount,
        insert: Boolean,
        requireNearProject: Boolean = true,
    ): BuilderResourceMutation = BuilderResourceMutation(
        amount = amount,
        insert = insert,
        sources = listOf(
            BuilderResourceInventoryMutation(
                kind = BuilderResourceSourceKind.PLAYER,
                playerId = playerId,
                requireNearProject = requireNearProject,
                before = listOf(if (insert) null else "AAAA"),
                after = listOf(if (insert) "DDDD" else null),
            ),
        ),
    ).validated(playerId)

    class FakePort(
        var blockData: String = "minecraft:dirt",
        var mutable: Boolean = true,
        var inputAvailable: Boolean = true,
        var outputSpace: Boolean = true,
        var outputFailure: Boolean = false,
        var applyFailureAfterMutation: Boolean = false,
        var companionUnavailable: Boolean = false,
        var previous: BuilderConstructionStep? = null,
        var inputReconcileResult: BuilderResourceMutationResult = BuilderResourceMutationResult.APPLIED,
        var lootApplied: Boolean = true,
    ) : BuilderConstructionProjectPort {
        var removed = 0
        var returned = 0
        var stored = 0
        var applied = 0
        private var inputApplied = false
        private var outputApplied = false
        private val blocks = mutableMapOf<BuilderBlockPos, String>()

        fun seed(position: BuilderBlockPos, data: String) {
            blocks[position] = data
        }

        override fun currentBlockData(position: BuilderBlockPos): String = blocks[position] ?: blockData

        override fun previousPrimary(project: BuilderConstructionProjectRecord, step: BuilderConstructionStep) = previous

        override fun observeLegacyDelivery(project: BuilderConstructionProjectRecord, mutation: BuilderResourceMutation) =
            if (outputFailure) BuilderResourceMutationResult.CONFLICT else BuilderResourceMutationResult.APPLIED

        override fun isStepApplied(step: BuilderConstructionStep): Boolean =
            currentBlockData(step.change.position) == step.change.afterBlockData &&
                (step.lootTableKey == null || lootApplied)

        override fun canModify(
            project: BuilderConstructionProjectRecord,
            step: BuilderConstructionStep,
        ): Boolean = mutable

        override fun prepareInput(
            playerId: UUID,
            project: BuilderConstructionProjectRecord,
            input: BuilderItemAmount,
        ): BuilderResourceMutation? = mutation(input, insert = false).takeIf { inputAvailable }

        override fun prepareOutput(
            playerId: UUID,
            project: BuilderConstructionProjectRecord,
            output: BuilderItemAmount,
        ): BuilderResourceMutation? = mutation(output, insert = true).takeIf { outputSpace }

        override fun reconcileResource(
            project: BuilderConstructionProjectRecord,
            mutation: BuilderResourceMutation,
        ): BuilderResourceMutationResult {
            if (mutation.insert) {
                if (outputFailure) return BuilderResourceMutationResult.CONFLICT
                if (!outputApplied) {
                    stored += mutation.amount.amount
                    outputApplied = true
                }
            } else if (inputReconcileResult != BuilderResourceMutationResult.APPLIED) {
                return inputReconcileResult
            } else if (!inputApplied) {
                removed += mutation.amount.amount
                inputApplied = true
            }
            return BuilderResourceMutationResult.APPLIED
        }

        override fun rollbackResource(
            project: BuilderConstructionProjectRecord,
            mutation: BuilderResourceMutation,
        ): BuilderResourceMutationResult {
            if (!mutation.insert && inputApplied) {
                returned += mutation.amount.amount
                inputApplied = false
            }
            return BuilderResourceMutationResult.APPLIED
        }

        override fun apply(project: BuilderConstructionProjectRecord, step: BuilderConstructionStep): Int {
            if (companionUnavailable) throw BuilderConstructionTemporarilyUnavailableException("chunk_unloaded")
            applied += 1
            blocks[step.change.position] = step.change.afterBlockData
            blockData = step.change.afterBlockData
            if (step.lootTableKey != null) lootApplied = true
            if (applyFailureAfterMutation) error("CoreProtect failed after the block changed")
            return 1
        }
    }

    fun advanceToOutputPending(port: FakePort): BuilderConstructionProjectRecord {
        val inputPrepared = checkNotNull(BuilderConstructionProjectController.tick(active(), createdAt + 2, port))
        inputPrepared.state shouldBe BuilderConstructionProjectState.INPUT_PREPARED
        port.removed shouldBe 0
        port.applied shouldBe 0
        val worldPrepared = checkNotNull(
            BuilderConstructionProjectController.tick(inputPrepared, createdAt + 3, port),
        )
        worldPrepared.state shouldBe BuilderConstructionProjectState.WORLD_PREPARED
        port.removed shouldBe 1
        port.applied shouldBe 0
        return checkNotNull(BuilderConstructionProjectController.tick(worldPrepared, createdAt + 4, port)).also {
            it.state shouldBe BuilderConstructionProjectState.OUTPUT_PENDING
        }
    }

    test("validated construction advances a bounded batch without scanning the remaining plan") {
        val source = pureProject(10_000)
        val changes = CountingConstructionList(source.plan.changes)
        val steps = CountingConstructionList(source.steps)
        val current = source.copy(plan = source.plan.copy(changes = changes), steps = steps).validated()
        changes.reads = 0
        steps.reads = 0
        val target = BuilderConstructionProjectController.tickValidated(current, createdAt + 2, FakePort(), 4)!!
        target.cursor shouldBe 4
        changes.reads shouldBe 0
        (steps.reads < 100) shouldBe true
        BuilderConstructionProjectTransitionRules.validate(current, target)
        (changes.reads >= 10_000) shouldBe true
    }

    test("missing material pauses before mutating the block") {
        val port = FakePort(inputAvailable = false)

        val result = BuilderConstructionProjectController.tick(active(), createdAt + 2, port)!!

        result.state shouldBe BuilderConstructionProjectState.WAITING_MATERIALS
        result.cursor shouldBe 0
        port.applied shouldBe 0
        port.removed shouldBe 0

        BuilderConstructionProjectController.tick(result, createdAt + 3, port) shouldBe null
        port.inputAvailable = true
        BuilderConstructionProjectController.tick(result, createdAt + 4, port)?.state shouldBe
            BuilderConstructionProjectState.INPUT_PREPARED
    }

    test("pure no-exchange steps are applied in a bounded physical block batch") {
        val port = FakePort()
        val project = pureProject(stepCount = 4)
        project.steps.forEach { port.seed(it.change.position, it.change.beforeBlockData) }
        val worldPrepared = checkNotNull(BuilderConstructionProjectController.tick(project, createdAt + 2, port))

        worldPrepared.state shouldBe BuilderConstructionProjectState.WORLD_PREPARED
        val batched = checkNotNull(
            BuilderConstructionProjectController.tick(
                worldPrepared,
                createdAt + 3,
                port,
                maxBlocksPerCycle = 3,
            ),
        )

        batched.state shouldBe BuilderConstructionProjectState.ACTIVE
        batched.cursor shouldBe 3
        port.applied shouldBe 3
    }

    test("active pure steps do not spend an extra cycle on durable preparation") {
        val port = FakePort()
        val project = pureProject(stepCount = 4)
        project.steps.forEach { port.seed(it.change.position, it.change.beforeBlockData) }

        val batched = checkNotNull(
            BuilderConstructionProjectController.tick(
                project,
                createdAt + 2,
                port,
                maxBlocksPerCycle = 3,
            ),
        )

        batched.state shouldBe BuilderConstructionProjectState.ACTIVE
        batched.cursor shouldBe 3
        port.applied shouldBe 3
    }

    test("already-applied pure steps still consume the batch step budget") {
        val port = FakePort()
        val project = pureProject(stepCount = 6)
        project.steps.forEach { port.seed(it.change.position, it.change.afterBlockData) }

        val batched = checkNotNull(
            BuilderConstructionProjectController.tick(
                project,
                createdAt + 2,
                port,
                maxBlocksPerCycle = 3,
            ),
        )

        batched.state shouldBe BuilderConstructionProjectState.ACTIVE
        batched.cursor shouldBe 3
        port.applied shouldBe 0
    }

    test("construction cadence throttles pure batches but never resource stages") {
        val pure = pureProject(stepCount = 2)
        val resource = active()

        BuilderConstructionCadencePolicy.TIMER_PERIOD_TICKS shouldBe 1L
        (0L..5L).map { tick ->
            BuilderConstructionCadencePolicy.shouldRun(pure, tick, pureBatchPeriodTicks = 3L)
        } shouldBe listOf(true, false, false, true, false, false)
        (0L..5L).all { tick ->
            BuilderConstructionCadencePolicy.shouldRun(resource, tick, pureBatchPeriodTicks = 3L)
        } shouldBe true
    }

    test("inventory movement after planning pauses for a fresh material snapshot") {
        val port = FakePort()
        val inputPrepared = checkNotNull(BuilderConstructionProjectController.tick(active(), createdAt + 2, port))
        inputPrepared.state shouldBe BuilderConstructionProjectState.INPUT_PREPARED
        port.inputReconcileResult = BuilderResourceMutationResult.STALE

        val paused = checkNotNull(BuilderConstructionProjectController.tick(inputPrepared, createdAt + 3, port))

        paused.state shouldBe BuilderConstructionProjectState.WAITING_MATERIALS
        paused.cursor shouldBe 0
        port.removed shouldBe 0
        port.applied shouldBe 0
    }

    test("a verified legacy native receipt only advances the cursor without reinserting") {
        val port = FakePort()

        val pending = advanceToOutputPending(port)
        port.stored shouldBe 0

        val delivering = pending.deliveringOutput(mutation(dirt, insert = true), createdAt + 5)
        delivering.state shouldBe BuilderConstructionProjectState.DELIVERING_OUTPUT
        port.stored shouldBe 0

        val result = BuilderConstructionProjectController.tick(delivering, createdAt + 6, port)

        result?.state shouldBe BuilderConstructionProjectState.COMPLETED
        result?.cursor shouldBe 1
        port.removed shouldBe 1
        port.stored shouldBe 0
        port.applied shouldBe 1
    }

    test("a full bag does not stall new outputs but an ambiguous earlier wait needs review") {
        val port = FakePort(outputSpace = false)
        val pending = advanceToOutputPending(port)
        val waiting = pending.waitingForOutput(createdAt + 5)

        waiting.state shouldBe BuilderConstructionProjectState.WAITING_OUTPUT_SPACE
        waiting.cursor shouldBe 0
        waiting.pendingOutput shouldBe dirt
        port.blockData shouldBe "minecraft:stone"

        BuilderConstructionProjectController.tick(waiting, createdAt + 6, port)?.state shouldBe
            BuilderConstructionProjectState.RECOVERY_REQUIRED
        val completed = BuilderConstructionProjectController.tick(pending, createdAt + 6, port)
        completed?.state shouldBe BuilderConstructionProjectState.COMPLETED
        completed?.cursor shouldBe 1
        port.removed shouldBe 1
        port.stored shouldBe 0
        port.applied shouldBe 1
    }

    test("a pending terrain replacement rolled back by server crash cannot generate a refund") {
        val pending = advanceToOutputPending(FakePort())
        val originalTerrain = FakePort(blockData = change.beforeBlockData)
        val result = checkNotNull(BuilderConstructionProjectController.tick(pending, createdAt + 5, originalTerrain))
        result.state shouldBe BuilderConstructionProjectState.RECOVERY_REQUIRED
        result.cursor shouldBe 0
        originalTerrain.stored shouldBe 0
        originalTerrain.applied shouldBe 0
    }

    test("an unloaded companion retries the already paid primary, including in a pure batch") {
        val port = FakePort(companionUnavailable = true)
        val pending = checkNotNull(BuilderConstructionProjectController.tick(active(), createdAt + 2, port))
        val paid = checkNotNull(BuilderConstructionProjectController.tick(pending, createdAt + 3, port))
        repeat(3) { BuilderConstructionProjectController.tick(paid, createdAt + 4 + it, port) shouldBe null }
        port.removed shouldBe 1
        port.returned shouldBe 0
        port.applied shouldBe 0
        port.companionUnavailable = false
        BuilderConstructionProjectController.tick(paid, createdAt + 7, port)?.state shouldBe
            BuilderConstructionProjectState.OUTPUT_PENDING
        port.removed shouldBe 1
        port.applied shouldBe 1
        val pure = pureProject(4)
        val unloaded = FakePort(blockData = pure.steps[0].change.beforeBlockData, companionUnavailable = true)
        BuilderConstructionProjectController.tick(pure, createdAt + 2, unloaded, 4) shouldBe null
    }

    test("a displaced companion needs its exact adjacent primary and both after images") {
        val bottom = change.copy(beforeBlockData = "minecraft:air", afterBlockData = "minecraft:oak_door[half=lower]")
        val top = change.copy(position = change.position.copy(y = 65), afterBlockData = "minecraft:oak_door[half=upper]")
        val first = BuilderConstructionStep(bottom, stone, null)
        val second = BuilderConstructionStep(top, null, dirt)
        val record = active().copy(cursor = 1, plan = plan.copy(changes = listOf(bottom, top)),
            steps = listOf(first, second)).validated()
        val port = FakePort(blockData = top.afterBlockData)
        BuilderConstructionProjectController.tick(record, createdAt + 2, port)?.state shouldBe
            BuilderConstructionProjectState.RECOVERY_REQUIRED
        port.previous = first
        BuilderConstructionProjectController.tick(record, createdAt + 3, port)?.state shouldBe
            BuilderConstructionProjectState.RECOVERY_REQUIRED
        port.seed(bottom.position, bottom.afterBlockData)
        val output = checkNotNull(BuilderConstructionProjectController.tick(record, createdAt + 4, port))
        output.pendingOutput shouldBe dirt
        output.state shouldBe BuilderConstructionProjectState.OUTPUT_PENDING
        BuilderConstructionProjectController.tick(output, createdAt + 5, port)?.state shouldBe
            BuilderConstructionProjectState.COMPLETED
        port.removed shouldBe 0
        port.applied shouldBe 0
    }

    test("failed or ambiguous output delivery never retries from the delivering state") {
        val port = FakePort()
        val pending = advanceToOutputPending(port)
        val delivering = pending.deliveringOutput(mutation(dirt, insert = true), createdAt + 5)
        port.outputFailure = true

        val recovery = BuilderConstructionProjectController.tick(delivering, createdAt + 6, port)

        recovery?.state shouldBe BuilderConstructionProjectState.RECOVERY_REQUIRED
        port.stored shouldBe 0
    }

    test("protection denial and unexpected world state enter recovery without touching resources") {
        val denied = FakePort(mutable = false)
        val deniedResult = BuilderConstructionProjectController.tick(active(), createdAt + 2, denied)
        deniedResult?.state shouldBe BuilderConstructionProjectState.RECOVERY_REQUIRED
        denied.removed shouldBe 0

        val drifted = FakePort(blockData = "minecraft:oak_planks")
        val driftedResult = BuilderConstructionProjectController.tick(active(), createdAt + 2, drifted)
        driftedResult?.state shouldBe BuilderConstructionProjectState.RECOVERY_REQUIRED
        drifted.applied shouldBe 0
    }

    test("an atomic bed companion already placed over seagrass advances instead of entering recovery") {
        val foot = BuilderBlockChange(
            BuilderBlockPos(worldId, 10, 46, 10),
            "minecraft:water[level=0]",
            "minecraft:brown_bed[facing=north,occupied=false,part=foot]",
        )
        val head = BuilderBlockChange(
            BuilderBlockPos(worldId, 10, 46, 9),
            "minecraft:seagrass",
            "minecraft:brown_bed[facing=north,occupied=false,part=head]",
        )
        val bedPlan = plan.copy(
            changes = listOf(foot, head),
            costs = listOf(book),
            rewards = emptyList(),
        )
        val bedProject = BuilderConstructionProjectRecord(
            projectId = projectId,
            playerId = playerId,
            playerName = "Builder",
            plan = bedPlan,
            steps = listOf(
                BuilderConstructionStep(foot, requiredMaterial = null, output = null),
                BuilderConstructionStep(head, requiredMaterial = null, output = null),
            ),
            bookCost = book,
            state = BuilderConstructionProjectState.ACTIVE,
            cursor = 1,
            createdAtMillis = createdAt,
            updatedAtMillis = createdAt + 1,
        ).validated()
        val port = FakePort(blockData = head.afterBlockData)

        val completed = BuilderConstructionProjectController.tick(bedProject, createdAt + 2, port)

        completed?.state shouldBe BuilderConstructionProjectState.COMPLETED
        completed?.cursor shouldBe 2
        port.applied shouldBe 0
        port.removed shouldBe 0
    }

    test("world-prepared replay observes an already applied block without applying or debiting twice") {
        val port = FakePort()
        val inputPrepared = checkNotNull(BuilderConstructionProjectController.tick(active(), createdAt + 2, port))
        val worldPrepared = checkNotNull(
            BuilderConstructionProjectController.tick(inputPrepared, createdAt + 3, port),
        )
        port.blockData = change.afterBlockData

        val result = BuilderConstructionProjectController.tick(worldPrepared, createdAt + 4, port)

        result?.state shouldBe BuilderConstructionProjectState.OUTPUT_PENDING
        port.removed shouldBe 1
        port.applied shouldBe 0
        port.returned shouldBe 0
    }

    test("world-prepared replay completes a chest whose loot table was not durably applied") {
        val chestChange = BuilderBlockChange(
            change.position,
            "minecraft:air",
            "minecraft:chest[facing=north,type=single,waterlogged=false]",
        )
        val chestStep = BuilderConstructionStep(
            change = chestChange,
            requiredMaterial = null,
            output = null,
            lootTableKey = "minecraft:chests/spawn_bonus_chest",
        )
        val worldPrepared = active().copy(
            plan = plan.copy(changes = listOf(chestChange), costs = listOf(book), rewards = emptyList()),
            steps = listOf(chestStep),
            state = BuilderConstructionProjectState.WORLD_PREPARED,
            pendingResourceMutation = null,
        ).validated()
        val port = FakePort(blockData = chestChange.afterBlockData, lootApplied = false)

        val result = BuilderConstructionProjectController.tick(worldPrepared, createdAt + 4, port)

        result?.state shouldBe BuilderConstructionProjectState.COMPLETED
        result?.cursor shouldBe 1
        port.applied shouldBe 1
        port.lootApplied shouldBe true
    }

    test("post-mutation logging failure never refunds input when the world proves the change landed") {
        val port = FakePort(applyFailureAfterMutation = true)
        val inputPrepared = checkNotNull(BuilderConstructionProjectController.tick(active(), createdAt + 2, port))
        val worldPrepared = checkNotNull(
            BuilderConstructionProjectController.tick(inputPrepared, createdAt + 3, port),
        )

        val result = BuilderConstructionProjectController.tick(worldPrepared, createdAt + 4, port)

        result?.state shouldBe BuilderConstructionProjectState.OUTPUT_PENDING
        port.applied shouldBe 1
        port.returned shouldBe 0
    }

    test("permission revocation after a durable debit compensates input and stops for review") {
        val port = FakePort()
        val inputPrepared = checkNotNull(BuilderConstructionProjectController.tick(active(), createdAt + 2, port))
        val worldPrepared = checkNotNull(
            BuilderConstructionProjectController.tick(inputPrepared, createdAt + 3, port),
        )
        port.mutable = false

        val result = BuilderConstructionProjectController.tick(worldPrepared, createdAt + 4, port)

        result?.state shouldBe BuilderConstructionProjectState.RECOVERY_REQUIRED
        port.removed shouldBe 1
        port.returned shouldBe 1
        port.applied shouldBe 0
    }

    test("an input-prepared receipt loaded after a crash resumes idempotently without a second debit") {
        val port = FakePort()
        val inputPrepared = checkNotNull(BuilderConstructionProjectController.tick(active(), createdAt + 2, port))

        val normalized = BuilderConstructionRecoveryPolicy.normalizeLoaded(inputPrepared, createdAt + 3)
        val worldPrepared = BuilderConstructionProjectController.tick(normalized, createdAt + 4, port)

        normalized.state shouldBe BuilderConstructionProjectState.INPUT_PREPARED
        worldPrepared?.state shouldBe BuilderConstructionProjectState.WORLD_PREPARED
        port.removed shouldBe 1
        port.applied shouldBe 0
    }

    test("confirmed persistence rejection replays the receipt without debiting twice") {
        val port = FakePort()
        val inputPrepared = checkNotNull(BuilderConstructionProjectController.tick(active(), createdAt + 2, port))
        val worldPrepared = checkNotNull(
            BuilderConstructionProjectController.tick(inputPrepared, createdAt + 3, port),
        )

        BuilderConstructionTransitionFailurePolicy.requiresRecovery(inputPrepared, worldPrepared) shouldBe true
        BuilderConstructionProjectController.tick(inputPrepared, createdAt + 4, port)?.state shouldBe
            BuilderConstructionProjectState.WORLD_PREPARED
        port.removed shouldBe 1
    }

    test("durable activation waits for an unavailable player and reconciles the same book receipt once") {
        val pending = active().copy(state = BuilderConstructionProjectState.PREPARED, bookDebited = false, updatedAtMillis = createdAt)
            .activationPrepared(mutation(book, insert = false, requireNearProject = false))
        val port = FakePort(inputReconcileResult = BuilderResourceMutationResult.RETRY)
        BuilderConstructionProjectController.tickValidated(pending, createdAt + 1, port) shouldBe null
        port.removed shouldBe 0
        port.applied shouldBe 0
        port.inputReconcileResult = BuilderResourceMutationResult.APPLIED
        BuilderConstructionProjectController.tickValidated(pending, createdAt + 2, port)?.state shouldBe
            BuilderConstructionProjectState.ACTIVE
        BuilderConstructionProjectController.tickValidated(pending, createdAt + 3, port)?.state shouldBe
            BuilderConstructionProjectState.ACTIVE
        port.removed shouldBe 1
        port.applied shouldBe 0
    }

    test("inventory changed while initial commit was pending cancels without debit or world writes") {
        val pending = active().copy(state = BuilderConstructionProjectState.PREPARED, bookDebited = false, updatedAtMillis = createdAt)
            .activationPrepared(mutation(book, insert = false, requireNearProject = false))
        val port = FakePort(inputReconcileResult = BuilderResourceMutationResult.STALE)
        BuilderConstructionProjectController.tickValidated(pending, createdAt + 1, port)?.state shouldBe
            BuilderConstructionProjectState.CANCELLED
        port.removed shouldBe 0
        port.applied shouldBe 0
    }

    test("confirmed persistence rejection requires recovery only after a value mutation") {
        val prepared = active().copy(state = BuilderConstructionProjectState.PREPARED, bookDebited = false, updatedAtMillis = createdAt).validated()
        val preparedWithReceipt = prepared.activationPrepared(
            mutation(book, insert = false, requireNearProject = false),
        )
        val activeWithReceipt = preparedWithReceipt.activated(createdAt + 1)
        val flowPort = FakePort()
        val inputPrepared = checkNotNull(
            BuilderConstructionProjectController.tick(activeWithReceipt, createdAt + 2, flowPort),
        )
        val worldPrepared = checkNotNull(
            BuilderConstructionProjectController.tick(inputPrepared, createdAt + 3, flowPort),
        )
        val outputPending = checkNotNull(
            BuilderConstructionProjectController.tick(worldPrepared, createdAt + 4, flowPort),
        )
        val delivering = outputPending.deliveringOutput(mutation(dirt, insert = true), createdAt + 5)
        val advanced = BuilderConstructionProjectController.tick(delivering, createdAt + 6, flowPort)

        BuilderConstructionTransitionFailurePolicy.requiresRecovery(
            preparedWithReceipt,
            preparedWithReceipt.activated(createdAt + 1),
        ) shouldBe true
        BuilderConstructionTransitionFailurePolicy.requiresRecovery(inputPrepared, worldPrepared) shouldBe true
        BuilderConstructionTransitionFailurePolicy.requiresRecovery(worldPrepared, outputPending) shouldBe true
        BuilderConstructionTransitionFailurePolicy.requiresRecovery(delivering, checkNotNull(advanced)) shouldBe true

        BuilderConstructionTransitionFailurePolicy.requiresRecovery(
            inputPrepared,
            inputPrepared.waitingForMaterials(createdAt + 7),
        ) shouldBe false
        BuilderConstructionTransitionFailurePolicy.requiresRecovery(
            delivering,
            delivering.waitingForOutput(createdAt + 8),
        ) shouldBe false
    }
})

private class CountingConstructionList<T>(private val values: List<T>) : AbstractList<T>() {
    var reads = 0
    override val size: Int get() = values.size
    override fun get(index: Int): T { reads++; return values[index] }
}
