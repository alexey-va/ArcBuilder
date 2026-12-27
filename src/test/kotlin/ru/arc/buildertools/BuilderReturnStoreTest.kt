package ru.arc.buildertools

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.core.BoundedAsyncExecutor
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class BuilderReturnStoreTest : FunSpec({
    val owner = UUID.randomUUID()
    val other = UUID.randomUUID()
    val project = UUID.randomUUID()
    val now = 1_800_000_000_000L
    val cutoff = now - TimeUnit.DAYS.toMillis(30)
    val sand = BuilderItemAmount("AAAA", "minecraft:sand", 37)
    val special = sand.copy(itemBase64 = "BBBB", amount = 5)
    fun credited(id: UUID = owner) = BuilderReturnBox(id).credit(project, 116, sand, cutoff - 10)

    test("group by exact item bytes, isolate owners and keep a cursor after partial settlement") {
        val box = credited().credit(project, 120, special, now).credit(project, 122, sand, now)
        box.stock shouldBe listOf(sand.copy(amount = 74), special)
        val claim = BuilderReturnClaim(UUID.randomUUID(), listOf(sand.copy(amount = 44), special.copy(amount = 2)))
        val reserved = box.reserve(claim)
        reserved.count shouldBe 79
        shouldThrow<IllegalArgumentException> { reserved.reserve(claim) }
        shouldThrow<IllegalArgumentException> { reserved.settle(UUID.randomUUID(), true) }
        shouldThrow<IllegalArgumentException> { box.reserve(claim.copy(items = listOf(sand.copy(amount = 75)))) }
        reserved.settle(claim.token, false) shouldBe box
        val balance = reserved.credit(UUID.randomUUID(), 0, special, now + 1).settle(claim.token, true)
        balance.stock shouldBe listOf(sand.copy(amount = 30), special.copy(amount = 8))
        balance.credit(project, 122, sand, now + 2) shouldBe balance
        shouldThrow<IllegalArgumentException> { balance.credit(project, 116, sand, now + 2) }
        credited(other).count shouldBe 37L
    }

    test("not a millisecond before 30 days, a fresh visit resets the clock and a pending claim cannot burn") {
        val box = credited()
        box.expire(now - 1, cutoff) shouldBe box
        box.expire(now, cutoff + 1) shouldBe box
        box.expire(now, 0) shouldBe box
        box.copy(lastPresence = cutoff + 1).expire(now, cutoff).count shouldBe 37L
        box.copy(lastPresence = now).expire(now, cutoff).count shouldBe 37L
        val claimed = box.reserve(BuilderReturnClaim(UUID.randomUUID(), listOf(sand)))
        claimed.expire(now, cutoff) shouldBe claimed
        val expired = box.expire(now, cutoff)
        expired.count shouldBe 0L
        expired.expiredNotice shouldBe 37L
        expired.expire(now + 1, cutoff) shouldBe expired
        expired.credit(project, 116, sand, now + 2) shouldBe expired
        // The owner's policy is absence, not the age of an individual parcel.
        box.copy(lastCredit = now - 1).expire(now, cutoff).expiredNotice shouldBe 37L
    }

    test("restart preserves uncertain claims and isolates a broken account without replacing evidence") {
        val root = Files.createTempDirectory("builder-returns-isolation")
        val store = BuilderReturnStore(root)
        store.load()
        store.update(other) { credited(other) }
        val record = store.update(owner) { credited().reserve(BuilderReturnClaim(UUID.randomUUID(), listOf(sand))) }
        val file = root.resolve("data/builder-construction-returns/$other.json")
        Files.writeString(file, "{broken")
        val restored = BuilderReturnStore(root)
        restored.load()
        restored.current(owner) shouldBe record
        restored.unavailableCount shouldBe 1
        restored.available(other) shouldBe false
        shouldThrow<IllegalStateException> { restored.update(other) { credited(other) } }
        Files.readString(file) shouldBe "{broken"
        restored.update(owner) { it.settle(record.pending!!.token, true) }.count shouldBe 0L
        BuilderReturnStore(root).also { it.load() }.current(owner)?.count shouldBe 0L
    }

    test("a sweep needs two matching network readings and excludes online owners, new credits, claims and late logins") {
        BoundedAsyncExecutor("builder-expiry-test").use { worker ->
            val store = BuilderReturnStore(Files.createTempDirectory("builder-returns-race"))
            val empty = UUID.randomUUID()
            val active = UUID.randomUUID()
            val creditedLate = UUID.randomUUID()
            val loggedIn = UUID.randomUUID()
            val claimed = UUID.randomUUID()
            val local = UUID.randomUUID()
            val ids = listOf(owner, other, empty, active, creditedLate, loggedIn, claimed, local)
            ids.forEach { id -> store.update(id) { credited(id) } }
            var calls = 0
            lateinit var expiry: BuilderReturnExpiry
            fun observations(candidates: Collection<UUID>): CompletableFuture<Map<UUID, Long>> {
                calls++
                (local in candidates) shouldBe false
                val observed = candidates.filterNot { it == empty }.associateWith {
                    when {
                        it == other && calls == 2 -> cutoff - 1
                        it == active -> now
                        else -> cutoff
                    }
                }
                if (calls == 2) {
                    store.update(creditedLate) { it.credit(project, 117, special, now) }
                    store.update(claimed) { it.reserve(BuilderReturnClaim(UUID.randomUUID(), listOf(sand))) }
                    expiry.presence(loggedIn, true)
                }
                return CompletableFuture.completedFuture(observed)
            }
            var released = false
            expiry = BuilderReturnExpiry(store, worker, ::observations, { ids ->
                observations(ids).thenApply { data ->
                    object : BuilderReturnActivityGuard {
                        override fun lastSeen(owner: UUID) = data[owner]
                        override fun close() { released = true }
                    }
                }
            }, { throw it }, { now })
            expiry.use {
                it.presence(local, true)
                it.sweep().get(5, TimeUnit.SECONDS) shouldBe 1
                calls shouldBe 2
                released shouldBe true
                store.current(owner)?.expiredNotice shouldBe 37L
                store.current(creditedLate)?.count shouldBe 42L
                for (id in ids - owner) (store.current(id)!!.count > 0) shouldBe true
                it.presence(loggedIn, false)
                worker.submit { Unit }.get(5, TimeUnit.SECONDS)
                store.current(loggedIn)?.lastPresence shouldBe now
            }
        }
    }

    test("a full page without proof cannot starve the next account or turn an incomplete history into expiry") {
        BoundedAsyncExecutor("builder-expiry-pages").use { worker ->
            val store = BuilderReturnStore(Files.createTempDirectory("builder-returns-pages"))
            val owners = List(17) { UUID(0L, it.toLong() + 1) }
            owners.forEach { id -> store.update(id) { credited(id) } }
            val pages = mutableListOf<List<UUID>>()
            BuilderReturnExpiry(store, worker, { ids ->
                pages += ids.toList()
                CompletableFuture.completedFuture(emptyMap())
            }, { error("unexpected second probe") }, { throw it }, { now }).use { expiry ->
                repeat(3) { expiry.sweep().get(5, TimeUnit.SECONDS) shouldBe 0 }
                pages shouldBe listOf(owners.take(16), owners.drop(16), owners.take(16))
                store.occupiedCount shouldBe 17
            }
        }
    }

    test("a proxy visit inside the final account check invalidates a previously matching guard") {
        BoundedAsyncExecutor("builder-expiry-guard").use { worker ->
            val store = BuilderReturnStore(Files.createTempDirectory("builder-returns-final-guard"))
            val original = store.update(owner) { credited() }
            var reads = 0
            var released = false
            val guard = object : BuilderReturnActivityGuard {
                override fun lastSeen(owner: UUID) = if (++reads == 1) cutoff else null
                override fun close() { released = true }
            }
            BuilderReturnExpiry(store, worker, { CompletableFuture.completedFuture(mapOf(owner to cutoff)) },
                { CompletableFuture.completedFuture(guard) }, { throw it }, { now })
                .use { it.sweep().get(5, TimeUnit.SECONDS) shouldBe 0 }
            reads shouldBe 2
            released shouldBe true
            store.current(owner) shouldBe original
        }
    }

    test("missing activity or a shutdown in between probes keeps every item") {
        BoundedAsyncExecutor("builder-expiry-stop").use { worker ->
            val store = BuilderReturnStore(Files.createTempDirectory("builder-returns-stop"))
            val original = store.update(owner) { credited() }
            BuilderReturnExpiry(store, worker, { CompletableFuture.completedFuture(emptyMap()) }, { error("unexpected probe") },
                { throw it }, { now })
                .use { it.sweep().get(5, TimeUnit.SECONDS) shouldBe 0 }
            val late = CompletableFuture<Map<UUID, Long>>()
            val expiry = BuilderReturnExpiry(store, worker, { late }, { error("probe after shutdown") }, { throw it }, { now })
            val result = expiry.sweep()
            expiry.sweep().get() shouldBe 0
            expiry.close()
            late.complete(mapOf(owner to cutoff))
            result.get(5, TimeUnit.SECONDS) shouldBe 0
            store.current(owner) shouldBe original
        }
    }
})
