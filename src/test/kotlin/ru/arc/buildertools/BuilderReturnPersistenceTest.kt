package ru.arc.buildertools

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import net.kyori.adventure.nbt.BinaryTagIO
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.nbt.ListBinaryTag
import net.william278.husksync.HuskSync
import net.william278.husksync.api.BukkitHuskSyncAPI
import net.william278.husksync.data.Data
import net.william278.husksync.data.DataSnapshot
import net.william278.husksync.data.Identifier
import net.william278.husksync.data.Serializer
import net.william278.husksync.database.Database
import net.william278.husksync.event.BukkitDataSaveEvent
import net.william278.husksync.event.BukkitPreSyncEvent
import net.william278.husksync.event.BukkitSyncCompleteEvent
import net.william278.husksync.libraries.desertwell.util.Version
import net.william278.husksync.user.BukkitUser
import net.william278.husksync.user.User
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.OffsetDateTime
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

class BuilderReturnPersistenceTest : FunSpec({
    test("local binding and PDC read work with HuskSync classes hidden and reject a retired connection") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("Builder")
            val player = paper.addPlayer("LocalReturns")
            val worker = BoundedAsyncExecutor("local-returns-test", 1, 4, protectJvmShutdown = false)
            try {
                val type = WithoutHuskSync().loadClass(BuilderReturnPersistence::class.java.name)
                val factory = type.getField("Companion").get(null)
                val create = factory.javaClass.getMethod("create", JavaPlugin::class.java,
                    BoundedAsyncExecutor::class.java, java.lang.Boolean.TYPE)
                val bound = create.invoke(factory, plugin, worker, false)
                bound.javaClass.simpleName shouldBe "BuilderReturnPersistenceLocal"
                val ready = type.getMethod("ready", Player::class.java)
                val receipt = type.getMethod("receipt", Player::class.java)
                val required = create.invoke(factory, plugin, worker, true)
                ready.invoke(required, player) shouldBe false
                type.getMethod("inventoryReady", Player::class.java).invoke(required, player) shouldBe false
                (required as AutoCloseable).close()
                ready.invoke(bound, player) shouldBe true
                receipt.invoke(bound, player) shouldBe null
                val key = BuilderReturnPersistenceLocal.KEY
                val token = UUID.randomUUID()
                player.persistentDataContainer.set(key, PersistentDataType.STRING, "$token/${UUID.randomUUID()}")
                receipt.invoke(bound, player) shouldBe token
                player.persistentDataContainer.set(key, PersistentDataType.STRING, "bad marker")
                ready.invoke(bound, player) shouldBe false
                player.persistentDataContainer.remove(key)
                player.disconnect() shouldBe true
                ready.invoke(bound, player) shouldBe false
                (bound as AutoCloseable).close()
            } finally {
                worker.closeAsync().get(5, TimeUnit.SECONDS)
            }
        }
    }

    test("native file requires this save attempt and the exact slot quantity and components") {
        val file = Files.createTempFile("builder-return", ".dat")
        try {
            val item = CompoundBinaryTag.empty().putString("id", "minecraft:stone").putInt("count", 7)
                .put("components", CompoundBinaryTag.empty().putString("minecraft:custom_name", "Original"))
            val expected = ByteArrayOutputStream().also {
                BinaryTagIO.writer().write(item.putInt("DataVersion", 5000), it, BinaryTagIO.Compression.GZIP)
            }.toByteArray()
            val storage = listOf(null, expected, null)
            val marker = "${UUID.randomUUID()}/${UUID.randomUUID()}"
            val helmet = CompoundBinaryTag.empty().putString("id", "minecraft:iron_helmet")
            val shield = CompoundBinaryTag.empty().putString("id", "minecraft:shield")
            fun write(value: CompoundBinaryTag, slot: Byte = 1, legacyEquipment: Boolean = false) {
                val items = ListBinaryTag.builder().add(value.putByte("Slot", slot))
                if (legacyEquipment) {
                    items.add(helmet.putByte("Slot", 103))
                    items.add(shield.putByte("Slot", -106))
                }
                var root = CompoundBinaryTag.empty().put("Inventory", items.build()).put("BukkitValues",
                    CompoundBinaryTag.empty().putString(BuilderReturnPersistenceLocal.KEY.toString(), marker))
                if (!legacyEquipment) root = root.put("equipment",
                    CompoundBinaryTag.empty().put("head", helmet).put("offhand", shield))
                BinaryTagIO.writer().write(root, file, BinaryTagIO.Compression.GZIP)
            }
            write(item)
            BuilderReturnPersistenceLocal.verify(file, marker, storage)
            write(item, legacyEquipment = true)
            BuilderReturnPersistenceLocal.verify(file, marker, storage)
            shouldThrow<IllegalStateException> {
                BuilderReturnPersistenceLocal.verify(file, marker.substringBefore('/') + "/" + UUID.randomUUID(), storage)
            }
            for (bad in listOf(item.remove("components"), item.putInt("count", 6))) {
                write(bad)
                shouldThrow<IllegalStateException> { BuilderReturnPersistenceLocal.verify(file, marker, storage) }
            }
            write(item, 0)
            shouldThrow<IllegalStateException> { BuilderReturnPersistenceLocal.verify(file, marker, storage) }
            write(item, 42)
            shouldThrow<IllegalStateException> { BuilderReturnPersistenceLocal.verify(file, marker, storage) }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    test("only a completed unlocked sync may claim, and both servers retain their own last token") {
        withReturnSync { f ->
            f.spawn.ready(f.player) shouldBe false
            f.begin()
            f.complete()
            f.spawn.ready(f.player) shouldBe true
            f.locked = true
            f.spawn.ready(f.player) shouldBe false
            f.locked = false
            val first = UUID.randomUUID()
            f.player.inventory.setItem(0, ItemStack(Material.STONE, 7))
            val gate = f.blockWorker()
            val pending = f.spawn.persist(f.player, first)
            pending.isDone shouldBe false
            f.spawn.receipt(f.player) shouldBe first
            f.player.inventory.setItem(0, ItemStack(Material.STONE, 11))
            f.advance()
            gate.countDown()
            pending.get(5, TimeUnit.SECONDS)
            f.savedAmount() shouldBe "7"
            val wire = f.wire()
            f.begin()
            f.spawn.ready(f.player) shouldBe false
            f.restore(wire)
            f.complete()
            f.survival.receipt(f.player) shouldBe null
            val second = UUID.randomUUID()
            f.persist(second, f.survival)
            f.spawn.receipt(f.player) shouldBe first
            f.survival.receipt(f.player) shouldBe second
            f.persist(first)
            f.savedAmount() shouldBe "11"
            f.survival.receipt(f.player) shouldBe second
            f.begin()
            f.complete()
            f.spawn.receipt(f.player) shouldBe null
            f.restore("spawn=$first,spawn=$second")
            f.spawn.ready(f.player) shouldBe false
            f.restore(wire)
            f.spawn.ready(f.player) shouldBe true
        }
    }

    test("a swallowed write or changed SQL snapshot never acknowledges, even with matching token") {
        withReturnSync { f ->
            f.begin()
            f.complete()
            val token = UUID.randomUUID()
            for (bad in listOf("missing", "newer", "husksync:inventory", "arc:builder_returns", "husksync:health")) {
                f.fault = bad
                shouldThrow<ExecutionException> { f.persist(token) }
                f.spawn.receipt(f.player) shouldBe token
            }
            f.fault = null
            f.unpinned = 17
            f.admission() shouldBe false
            shouldThrow<ExecutionException> { f.persist(token) }
            f.unpinned = 16
            f.admission() shouldBe true
            f.persist(token)
            verify(exactly = 6) { f.database.addSnapshotWithoutRotation(any(), any()) }
            verify(exactly = 0) { f.database.addSnapshot(any(), any()) }
        }
    }

    test("a queued write retires at quit, and a late completion cannot authorize the next connection") {
        withReturnSync { f ->
            f.begin()
            f.complete()
            val release = f.blockWorker()
            val pending = f.spawn.persist(f.player, UUID.randomUUID())
            f.advance()
            f.player.disconnect() shouldBe true
            val replacement = PlayerMock(f.paper.server, f.player.name, f.player.uniqueId)
            f.paper.server.addPlayer(replacement)
            f.complete()
            f.spawn.ready(f.player) shouldBe false
            f.spawn.ready(replacement) shouldBe false
            release.countDown()
            shouldThrow<ExecutionException> { pending.get(5, TimeUnit.SECONDS) }
            verify(exactly = 0) { f.database.addSnapshotWithoutRotation(any(), any()) }
        }
    }

    test("fence survives a module reload, allows a fresh save and disconnect, and retires with ArcBuilder") {
        withReturnSync { f ->
            f.begin()
            f.complete()
            val old = f.now.minusMinutes(1)
            val token = UUID.randomUUID()
            f.persist(token)
            val oldAdmission = f.spawn.beforeReservation(f.player)
            f.spawn.close()
            f.spawn.ready(f.player) shouldBe false
            f.admission(oldAdmission) shouldBe false
            f.reopen().use { next ->
                next.ready(f.player) shouldBe true
                next.receipt(f.player) shouldBe token
                f.persist(token, next)
            }
            f.event(DataSnapshot.SaveCause.WORLD_SAVE, old).isCancelled shouldBe true
            f.event(DataSnapshot.SaveCause.WORLD_SAVE, f.now).isCancelled shouldBe false
            f.event(DataSnapshot.SaveCause.DISCONNECT, old).isCancelled shouldBe false
            f.advance()
            f.survival.ready(f.player) shouldBe true
            f.paper.server.pluginManager.disablePlugin(f.plugin)
            f.event(DataSnapshot.SaveCause.WORLD_SAVE, old).isCancelled shouldBe false
            f.owner.isEnabled shouldBe true
            f.survival.ready(f.player) shouldBe false
        }
    }

    test("NEW_USER may build but only SQL evidence for its own first world save unlocks returns") {
        withReturnSync { f ->
            f.complete()
            f.spawn.inventoryReady(f.player) shouldBe true
            f.spawn.ready(f.player) shouldBe false
            f.admission() shouldBe false
            val saved = f.event(DataSnapshot.SaveCause.WORLD_SAVE, f.now.minusMinutes(1))
            f.admission() shouldBe false
            f.baseline = f.profile(saved.data.id)
            f.admission() shouldBe true
            f.spawn.ready(f.player) shouldBe true
        }
    }

    test("a zero count needs SQL proof, and a skipped inventory cannot authorize a synchronized player") {
        withReturnSync { f ->
            f.begin("broken")
            f.complete()
            f.spawn.inventoryReady(f.player) shouldBe false
            f.begin()
            f.complete()
            f.unpinned = 0
            f.baseline = null
            f.admission() shouldBe false
            f.baseline = f.profile()
            f.admission() shouldBe false
            f.baseline = f.profile(pinned = true)
            f.admission() shouldBe true
            f.unpinned = 2
            f.baseline = f.profile(time = f.now.plusMinutes(1))
            f.admission() shouldBe false
            verify(exactly = 0) { f.database.addSnapshotWithoutRotation(any(), any()) }
        }
    }

    test("a death or newly accepted world save retires a snapshot queued for the profile worker") {
        withReturnSync { f ->
            f.begin()
            f.complete()
            for (death in listOf(false, true)) {
                val release = f.blockWorker()
                val pending = f.spawn.persist(f.player, UUID.randomUUID())
                f.advance()
                pending.isDone shouldBe false
                if (death) f.die()
                else f.event(DataSnapshot.SaveCause.WORLD_SAVE, f.now).isCancelled shouldBe false
                release.countDown()
                shouldThrow<ExecutionException> { pending.get(5, TimeUnit.SECONDS) }
                f.advance()
            }
            verify(exactly = 0) { f.database.addSnapshotWithoutRotation(any(), any()) }
        }
    }

    test("a recent incoming or accepted native snapshot delays only returns even before its SQL row is visible") {
        withReturnSync { f ->
            f.begin(time = f.now)
            f.complete()
            f.spawn.inventoryReady(f.player) shouldBe true
            f.advance(1_200)
            f.spawn.ready(f.player) shouldBe false
            f.advance(50)
            f.spawn.ready(f.player) shouldBe true
            f.event(DataSnapshot.SaveCause.WORLD_SAVE, f.now).isCancelled shouldBe false
            f.spawn.inventoryReady(f.player) shouldBe true
            f.spawn.ready(f.player) shouldBe false
            f.admission() shouldBe false
            verify(exactly = 0) { f.database.getLatestSnapshot(any()) }
            f.advance(1_000)
            f.spawn.ready(f.player) shouldBe true
            f.admission() shouldBe true
        }
    }

    test("a wait leaves the worker available and is invalidated on death, re-sync, quit or shutdown") {
        withReturnSync { f ->
            f.begin()
            f.complete()
            for (cause in listOf("death", "resync", "quit")) {
                val pending = f.spawn.persist(f.player, UUID.randomUUID())
                f.advance(200)
                f.drainWorker()
                pending.isDone shouldBe false
                when (cause) {
                    "death" -> f.die()
                    "resync" -> { f.begin(); f.complete() }
                    "quit" -> f.player.disconnect() shouldBe true
                }
                f.advance()
                shouldThrow<ExecutionException> { pending.get(5, TimeUnit.SECONDS) }
            }
            verify(exactly = 0) { f.database.addSnapshotWithoutRotation(any(), any()) }
        }
        withReturnSync { f ->
            f.begin()
            f.complete()
            val pending = f.spawn.persist(f.player, UUID.randomUUID())
            f.spawn.close()
            pending.isCompletedExceptionally shouldBe true
            f.scheduler.pendingCount() shouldBe 0
            f.advance()
            verify(exactly = 0) { f.database.addSnapshotWithoutRotation(any(), any()) }
        }
    }

    test("a delayed API insert sorts strictly behind a death disconnect or transfer made inside that insert") {
        for (death in listOf(true, false)) withReturnSync { f ->
            f.begin()
            f.complete()
            val captured = f.now // .750 may round into the following SQL second
            val release = f.blockInsideInsert()
            val pending = f.spawn.persist(f.player, UUID.randomUUID())
            f.advance(1_200)
            f.drainWorker()
            verify(exactly = 0) { f.database.addSnapshotWithoutRotation(any(), any()) }
            f.advance(50)
            f.awaitInsideInsert()
            if (death) f.die()
            f.player.disconnect() shouldBe true
            val disconnect = f.event(DataSnapshot.SaveCause.DISCONNECT, f.now)
            disconnect.isCancelled shouldBe false
            f.nativeRow = f.profile(disconnect.data.id, f.now)
            if (!death) {
                val replacement = PlayerMock(f.paper.server, f.player.name, f.player.uniqueId)
                f.paper.server.addPlayer(replacement)
                f.spawn.ready(replacement) shouldBe false
            }
            release.countDown()
            shouldThrow<ExecutionException> { pending.get(5, TimeUnit.SECONDS) }
            f.stored.timestamp shouldBe captured
            // Even rounding the old value up and truncating the new one cannot produce a tie.
            (captured.plusNanos(500_000_000).toEpochSecond() < f.now.toEpochSecond()) shouldBe true
            f.sqlWinner shouldBe disconnect.data.id
        }
    }

    test("a death inside an unrevokable insert precludes ACK even if the API row was read back intact") {
        withReturnSync { f ->
            f.begin()
            f.complete()
            val release = f.blockInsideInsert()
            val pending = f.spawn.persist(f.player, UUID.randomUUID())
            f.advance()
            f.awaitInsideInsert()
            f.die()
            release.countDown()
            shouldThrow<ExecutionException> { pending.get(5, TimeUnit.SECONDS) }
            f.sqlWinner shouldBe f.stored.id
        }
    }

    test("the first safe second suffices, an early tick re-arms, and clock reversal or changed SQL vetoes the write") {
        withReturnSync { f ->
            f.begin()
            f.complete()
            f.now = f.now.withNano(200_000_000)
            val first = f.spawn.persist(f.player, UUID.randomUUID())
            f.advance(800, wallMillis = 775)
            f.drainWorker()
            first.isDone shouldBe false
            f.advance(50)
            first.get(5, TimeUnit.SECONDS)

            val captured = f.now
            val release = f.blockWorker()
            val rollback = f.spawn.persist(f.player, UUID.randomUUID())
            f.advance()
            f.now = captured.plusNanos(50_000_000)
            release.countDown()
            shouldThrow<ExecutionException> { rollback.get(5, TimeUnit.SECONDS) }

            f.admission() shouldBe true
            val changed = f.spawn.persist(f.player, UUID.randomUUID())
            // The vendor returns the timestamp from the blob. SQL may have rounded it up.
            f.baseline = f.profile(time = f.now.minusSeconds(1).withNano(800_000_000))
            f.advance()
            shouldThrow<ExecutionException> { changed.get(5, TimeUnit.SECONDS) }
            verify(exactly = 1) { f.database.addSnapshotWithoutRotation(any(), any()) }
        }
    }
})

/** Re-load just the production boundary without ever resolving vendor classes through its parent. */
private class WithoutHuskSync : ClassLoader(BuilderReturnPersistence::class.java.classLoader) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (name.startsWith("net.william278.husksync.")) throw ClassNotFoundException(name)
        if (!name.startsWith("ru.arc.buildertools.BuilderReturnPersistence")) return super.loadClass(name, resolve)
        findLoadedClass(name)?.let { return it }
        val bytes = checkNotNull(getResourceAsStream(name.replace('.', '/') + ".class")).use { it.readBytes() }
        return defineClass(name, bytes, 0, bytes.size).also { if (resolve) resolveClass(it) }
    }
}

private fun withReturnSync(body: (ReturnSyncFixture) -> Unit) {
    MockBukkitTestRuntime.open().use { paper -> ReturnSyncFixture(paper).use(body) }
}

private class ReturnSyncFixture(val paper: MockBukkitTestRuntime) : AutoCloseable {
    val player = paper.addPlayer("SyncedReturns")
    val owner = paper.createSimplePlugin("HuskSync")
    val plugin = paper.createSimplePlugin("ArcBuilder")
    private val worker = BoundedAsyncExecutor("return-persistence-test", 1, 8, protectJvmShutdown = false)
    val scheduler = TestTaskScheduler()
    @Volatile var now: OffsetDateTime = OffsetDateTime.parse("2026-12-27T14:00:00.750Z")
    private val native = Thread.currentThread()
    private val api = mockk<BukkitHuskSyncAPI>()
    private val husk = mockk<HuskSync>()
    private val account = mockk<BukkitUser>()
    val database = mockk<Database>()
    private val key: Identifier = Identifier.from("arc", "builder_returns")
    private val serializer = slot<Serializer<Data>>()
    private val data = mutableMapOf<Identifier, Data>()
    private val gates = mutableListOf<CountDownLatch>()
    private val enteredInsert = CountDownLatch(1)
    private var insertGate: CountDownLatch? = null
    lateinit var stored: DataSnapshot.Packed
        private set
    var nativeRow: DataSnapshot.Packed? = null
    var sqlWinner: UUID? = null
        private set
    private var inserted = false
    var baseline: DataSnapshot.Packed? = null
    val spawn: BuilderReturnPersistence
    val survival: BuilderReturnPersistence
    var fault: String? = null
    var unpinned = 2
    var locked = false

    init {
        every { api.registerDataSerializer<Data>(key, capture(serializer)) } just Runs
        every { api.getDataSerializer(key) } answers { Optional.of(serializer.captured) }
        every { api.plugin } returns husk
        every { husk.database } returns database
        every { husk.isDisabling } returns false
        every { husk.settings.synchronization.maxUserDataSnapshots } returns 16
        every { husk.settings.synchronization.isFeatureEnabled(Identifier.INVENTORY) } returns true
        every { husk.settings.synchronization.doAutoPin(DataSnapshot.SaveCause.API) } returns false
        val inventory = mockk<Data.Items.Inventory>()
        every { husk.deserializeData(Identifier.INVENTORY, any(), any()) } answers {
            check(Thread.currentThread() !== native)
            check(secondArg<String>() != "broken")
            inventory
        }
        every { api.getUser(any<Player>()) } returns account
        every { account.uuid } returns player.uniqueId
        every { account.player } returns player
        every { account.isLocked } answers { locked }
        every { account.hasDisconnected() } returns false
        every { account.customDataStore } returns data
        every { account.createSnapshot(DataSnapshot.SaveCause.API) } answers {
            check(Thread.currentThread() === native)
            val payload = JsonObject().apply {
                addProperty("husksync:inventory", (player.inventory.getItem(0)?.amount ?: 0).toString())
                addProperty("husksync:health", "20")
                addProperty(key.toString(), wire())
            }
            packed(UUID.randomUUID(), JsonObject().apply { add("data", payload) }.toString())
        }
        baseline = profile()
        every { database.getUnpinnedSnapshotCount(any()) } answers {
            checkWorker(firstArg())
            inserted = false
            unpinned
        }
        every { database.addSnapshotWithoutRotation(any(), any()) } answers {
            checkWorker(firstArg())
            insertGate?.let { gate ->
                enteredInsert.countDown()
                check(gate.await(10, TimeUnit.SECONDS))
            }
            stored = secondArg()
            inserted = true
        }
        every { database.getLatestSnapshot(any()) } answers {
            checkWorker(firstArg())
            if (!inserted) return@answers Optional.ofNullable(baseline)
            // Deliberately give the late API insert priority on an ambiguous DATETIME tie.
            val newer = nativeRow?.takeIf {
                it.timestamp.toEpochSecond() > stored.timestamp.plusNanos(500_000_000).toEpochSecond()
            }
            sqlWinner = (newer ?: stored).id
            if (newer != null) return@answers Optional.of(newer)
            when (val bad = fault) {
                null -> Optional.of(stored)
                "missing" -> Optional.empty()
                "newer" -> Optional.of(packed(UUID.randomUUID(), stored.asJson(husk)))
                else -> {
                    val json = JsonParser.parseString(stored.asJson(husk)).asJsonObject
                    json.getAsJsonObject("data").addProperty(bad, "different")
                    Optional.of(packed(stored.id, json.toString()))
                }
            }
        }
        spawn = reopen()
        survival = reopen("survival")
    }

    private fun checkWorker(user: User) {
        check(Thread.currentThread() !== native && user.javaClass == User::class.java)
    }

    fun profile(
        id: UUID = UUID.randomUUID(),
        time: OffsetDateTime = now.minusMinutes(1),
        pinned: Boolean = false,
    ) = packed(id, """{"data":{"husksync:inventory":"valid"}}""", time, pinned)

    fun begin(inventory: String = "valid", time: OffsetDateTime = now.minusMinutes(1)) {
        val snapshot = packed(UUID.randomUUID(), """{"data":{"husksync:inventory":"$inventory"}}""", time)
        paper.callEvent(object : BukkitPreSyncEvent(account, snapshot, husk) {})
        drainWorker()
    }
    fun drainWorker() { worker.submit { Unit }.get(5, TimeUnit.SECONDS) }
    fun complete() { paper.callEvent(object : BukkitSyncCompleteEvent(account, husk) {}) }
    fun die() { paper.callEvent(PlayerDeathEvent(player, mockk(), mutableListOf(), 0, null, false)) }
    fun reopen(source: String = "spawn") = BuilderReturnPersistenceHuskSync(plugin, owner, worker, source, api, scheduler) {
        now.toInstant()
    }
    fun advance(millis: Long = 2_000, wallMillis: Long = millis) {
        now = now.plusNanos(wallMillis * 1_000_000)
        scheduler.advanceMs(millis)
    }
    fun persist(token: UUID, persistence: BuilderReturnPersistence = spawn) {
        val result = persistence.persist(player, token)
        advance()
        result.get(5, TimeUnit.SECONDS)
    }
    fun admission(check: () -> Boolean = spawn.beforeReservation(player)) = worker.submit(check).get(5, TimeUnit.SECONDS)
    fun wire(): String = serializer.captured.serialize(checkNotNull(data[key]))
    fun restore(wire: String) { serializer.captured.deserialize(wire).apply(account, husk) }
    fun savedAmount() = JsonParser.parseString(stored.asJson(husk)).asJsonObject
        .getAsJsonObject("data").get("husksync:inventory").asString

    private fun packed(
        id: UUID,
        json: String,
        time: OffsetDateTime = now,
        pinned: Boolean = false,
    ) = mockk<DataSnapshot.Packed>().also {
        every { it.id } returns id
        every { it.timestamp } returns time
        every { it.minecraftVersion } returns Version.fromString("26.3")
        every { it.asJson(husk) } returns json
        every { it.isInvalid } returns false
        every { it.isPinned } returns pinned
    }

    fun event(cause: DataSnapshot.SaveCause, time: OffsetDateTime): BukkitDataSaveEvent {
        val snapshot = mockk<DataSnapshot.Packed>()
        every { snapshot.id } returns UUID.randomUUID()
        every { snapshot.saveCause } returns cause
        every { snapshot.timestamp } returns time
        return paper.callEvent(object : BukkitDataSaveEvent(account, snapshot, husk) {})
    }

    fun blockWorker(): CountDownLatch {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1).also(gates::add)
        worker.submit { entered.countDown(); check(gate.await(10, TimeUnit.SECONDS)) }
        check(entered.await(5, TimeUnit.SECONDS))
        return gate
    }

    fun blockInsideInsert() = CountDownLatch(1).also {
        insertGate = it
        gates += it
    }
    fun awaitInsideInsert() { check(enteredInsert.await(5, TimeUnit.SECONDS)) }

    override fun close() {
        gates.forEach(CountDownLatch::countDown)
        spawn.close()
        survival.close()
        scheduler.close()
        worker.closeAsync().get(5, TimeUnit.SECONDS)
    }
}
