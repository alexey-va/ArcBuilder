package ru.arc.buildertools

import com.google.gson.Gson
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class BuilderConstructionReservationTest : FunSpec({
    val player = UUID.randomUUID()
    val operation = UUID.randomUUID()
    val server = "Survival"
    val instance = BuilderBookInstance(
        instanceId = UUID.randomUUID(),
        blueprintId = UUID.randomUUID(),
        transactionId = UUID.randomUUID(),
        mintedBy = UUID.randomUUID(),
        deliveryPlayerId = player,
        generation = 2,
        status = BuilderBookInstanceStatus.RESERVED,
        createdAtMillis = 1,
        reservationOperationId = operation,
        reservationPlayerId = player,
        reservationServer = server,
        reservedAtMillis = 2,
    ).validated()
    val change = BuilderBlockChange(BuilderBlockPos(UUID.randomUUID(), 1, 64, 1), "minecraft:air", "minecraft:stone")
    val book = BuilderItemAmount("AAAA", "minecraft:book", 1)
    val plan = BuilderPlan(
        id = operation,
        playerId = player,
        kind = BuilderPlanKind.BUILD_BOOK,
        changes = listOf(change),
        costs = listOf(book),
        rewards = emptyList(),
        bookBlueprintId = instance.blueprintId,
        bookInstanceId = instance.instanceId,
        bookInstanceGeneration = instance.generation,
        bookBuildingId = "player-blueprint.schem",
        bookSchematicSha256 = "a".repeat(64),
        createdAtMillis = 2,
        expiresAtMillis = 1_000,
    )
    val prepared = BuilderConstructionProjectRecord(
        projectId = operation,
        playerId = player,
        playerName = "Builder",
        plan = plan,
        steps = listOf(BuilderConstructionStep(change, null, null)),
        bookCost = book,
        state = BuilderConstructionProjectState.PREPARED,
        cursor = 0,
        pendingResourceMutation = BuilderResourceMutation(
            amount = book,
            insert = false,
            sources = listOf(
                BuilderResourceInventoryMutation(
                    kind = BuilderResourceSourceKind.PLAYER,
                    playerId = player,
                    requireNearProject = false,
                    before = listOf(book.itemBase64),
                    after = listOf(null),
                ),
            ),
        ),
        createdAtMillis = 2,
        updatedAtMillis = 3,
        applicationStartedAtMillis = 3,
        bookDebited = false,
    ).validated()
    val activated = prepared.activated(4)

    fun resolve(
        record: BuilderConstructionProjectRecord?,
        row: BuilderBookInstance = instance,
        legacy: BuilderPlan? = null,
    ) = BuilderConstructionReservation.resolve(server, row, record, legacy)

    test("restored construction stays reserved without a player or world, completion has its own finalizer") {
        listOf(
            prepared, prepared.recoveryRequired(4), activated, activated.paused(5),
            activated.waitingForMaterials(5), activated.recoveryRequired(5), activated.advanced(5),
        ).forEach { record -> resolve(record) shouldBe BuilderConstructionReservation.HOLD }
        resolve(null) shouldBe BuilderConstructionReservation.OTHER_OPERATION
        resolve(null, legacy = plan) shouldBe BuilderConstructionReservation.OTHER_OPERATION
    }

    test("cancelling at cursor zero releases before debit and consumes after debit even on replay") {
        val early = prepared.cancelled(4)
        val late = activated.cancelled(5)
        early.cursor shouldBe late.cursor
        early.applicationStartedAtMillis shouldBe late.applicationStartedAtMillis
        val gson = Gson()
        fun restored(record: BuilderConstructionProjectRecord) =
            gson.fromJson(gson.toJson(record), BuilderConstructionProjectRecord::class.java).validated()
        resolve(restored(early)) shouldBe BuilderConstructionReservation.RELEASE
        resolve(restored(late)) shouldBe BuilderConstructionReservation.CONSUME
    }

    test("a legacy cancellation without debit evidence or a conflicting journal cannot settle the claim") {
        val gson = Gson()
        val json = gson.toJsonTree(activated.cancelled(5)).asJsonObject.apply { remove("bookDebited") }
        val legacy = gson.fromJson(json, BuilderConstructionProjectRecord::class.java).validated()
        legacy.bookDebited shouldBe null
        resolve(legacy) shouldBe BuilderConstructionReservation.HOLD
        resolve(prepared.cancelled(4), legacy = plan) shouldBe BuilderConstructionReservation.HOLD
        resolve(activated.cancelled(5), legacy = plan) shouldBe BuilderConstructionReservation.HOLD
        resolve(null, legacy = plan.copy(bookInstanceGeneration = 1)) shouldBe BuilderConstructionReservation.HOLD
    }

    test("another server, operation, book, owner or generation never inherits a cancellation") {
        val others = listOf(
            instance.copy(reservationServer = "Spawn"),
            instance.copy(reservationServer = server.lowercase()),
            instance.copy(reservationOperationId = UUID.randomUUID()),
            instance.copy(instanceId = UUID.randomUUID()),
            instance.copy(blueprintId = UUID.randomUUID()),
            instance.copy(reservationPlayerId = UUID.randomUUID()),
            instance.copy(ownerId = UUID.randomUUID()),
            instance.copy(generation = 1),
            instance.copy(status = BuilderBookInstanceStatus.LISTED),
        )
        others.forEach { other ->
            resolve(prepared.cancelled(4), other) shouldBe BuilderConstructionReservation.HOLD
            resolve(activated.cancelled(5), other) shouldBe BuilderConstructionReservation.HOLD
        }
        resolve(null, instance.copy(reservationServer = "Spawn")) shouldBe BuilderConstructionReservation.HOLD
    }

    test("the SQL scan waits for both journals and skips new claims admitted during the read") {
        val scan = BuilderBookReservationScan()
        scan.begin(registryReady = true, recovering = true) shouldBe false
        scan.begin(registryReady = false, recovering = false) shouldBe false
        scan.begin(registryReady = true, recovering = false) shouldBe true
        scan.noteLive(operation)
        scan.begin(registryReady = true, recovering = false) shouldBe false
        val live = scan.finish()
        scan.noteLive(UUID.randomUUID())
        live shouldBe setOf(operation)
        scan.begin(registryReady = true, recovering = false) shouldBe false
    }
})
