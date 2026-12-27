package ru.arc.buildertools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import net.kyori.adventure.text.Component
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class BuilderReturnDeliveryTest : FunSpec({
    test("a full bag keeps its chest, a later partial stack accepts only what fits, side slots never change") {
        withDelivery {
            credit(ItemStack(Material.DIRT, 2), ItemStack(Material.SAND, 12))
            val inventory = player.inventory
            inventory.storageContents = Array<ItemStack?>(36) { ItemStack(Material.STONE, 64) }
            inventory.setItemInOffHand(ItemStack(Material.SAND, 4))
            inventory.setHelmet(ItemStack(Material.IRON_HELMET))
            inventory.setItem(20, ItemStack(Material.SAND, 62).apply {
                setItemMeta(itemMeta.also { it.displayName(Component.text("Different sand")) })
            })
            delivery.collect(player)
            messages.single() shouldBe ("full" to 14L)
            count() shouldBe 14L
            inventory.setItem(4, ItemStack(Material.SAND, 60))
            delivery.collect(player)
            delivery.collect(player)
            drain()
            messages.takeLast(3) shouldBe listOf("busy" to 0L, "received" to 4L, "remaining" to 10L)
            count() shouldBe 10L
            inventory.getItem(4)?.amount shouldBe 64
            inventory.getItem(20)?.amount shouldBe 62
            inventory.itemInOffHand.amount shouldBe 4
            inventory.helmet?.type shouldBe Material.IRON_HELMET
            inventory.setItem(10, null)
            inventory.setItem(11, null)
            delivery.collect(player)
            drain()
            count() shouldBe 0L
            inventory.getItem(10)?.type shouldBe Material.DIRT
            inventory.getItem(11)?.amount shouldBe 8
            delivery.collect(player)
            messages.last() shouldBe ("empty" to 0L)
            saves shouldBe 2
        }
    }

    test("an inventory edit between reserve and insertion cannot overwrite the player's new item") {
        withDelivery {
            credit(ItemStack(Material.SAND))
            delivery.collect(player)
            player.inventory.setItem(0, ItemStack(Material.DIAMOND))
            drain()
            player.inventory.getItem(0)?.type shouldBe Material.DIAMOND
            amount(Material.SAND) shouldBe 0
            count() shouldBe 1L
            box().pending shouldBe null
            saves shouldBe 0
        }
    }

    test("death, teleport or quit before a write cancels only the reservation, respawn retries after sync") {
        withDelivery {
            credit(ItemStack(Material.SAND, 27))
            repeat(3) {
                delivery.collect(player)
                delivery.interrupt(player.uniqueId)
                drain()
                box().pending shouldBe null
                count() shouldBe 27L
                amount(Material.SAND) shouldBe 0
            }
            synced = false
            delivery.schedule(player)
            scheduler.tick(20)
            drain()
            amount(Material.SAND) shouldBe 0
            synced = true
            scheduler.tick(20)
            drain()
            amount(Material.SAND) shouldBe 27
            saves shouldBe 1
            count() shouldBe 0L
        }
    }

    test("spawn teleports and world change do not lose an already scheduled login or respawn retry") {
        withDelivery {
            credit(ItemStack(Material.SAND, 6))
            delivery.schedule(player)
            delivery.interrupt(player.uniqueId)
            delivery.interrupt(player.uniqueId)
            scheduler.tick(20)
            drain()
            amount(Material.SAND) shouldBe 6
            credit(ItemStack(Material.SAND, 2))
            delivery.schedule(player)
            delivery.interrupt(player.uniqueId, retiring = true)
            scheduler.tick(20)
            drain()
            amount(Material.SAND) shouldBe 6
            count() shouldBe 2L
        }
    }

    test("a previous connection's queued write cannot cross a reconnect or a spectator switch") {
        withDelivery {
            credit(ItemStack(Material.SAND))
            delivery.collect(player)
            session = null
            drain()
            box().pending shouldBe null
            session = player
            player.gameMode = GameMode.SPECTATOR
            delivery.collect(player)
            drain()
            count() shouldBe 1L
            amount(Material.SAND) shouldBe 0
            player.gameMode = GameMode.SURVIVAL
            delivery.schedule(player)
            scheduler.tick(21)
            drain()
            amount(Material.SAND) shouldBe 1
        }
    }

    test("closing a runtime between reserve and the apply callback releases an unattempted claim") {
        withDelivery {
            credit(ItemStack(Material.SAND, 3))
            delivery.collect(player)
            delivery.close()
            drain()
            box().pending shouldBe null
            count() shouldBe 3L
            amount(Material.SAND) shouldBe 0
        }
    }

    test("a failed native acknowledgement needs the exact receipt and then confirms without reinserting") {
        withDelivery {
            credit(ItemStack(Material.SAND, 4))
            failSave = true
            delivery.collect(player)
            drain()
            val receipt = checkNotNull(box().pending).token
            amount(Material.SAND) shouldBe 4
            failures.size shouldBe 1
            checkNotNull(store.current(player.uniqueId)).pending?.token shouldBe receipt
            failSave = false
            token = null
            delivery.collect(player)
            drain()
            messages.last() shouldBe ("held" to 4L)
            saves shouldBe 1
            token = UUID.randomUUID()
            delivery.collect(player)
            saves shouldBe 1
            token = receipt
            delivery.collect(player)
            drain()
            count() shouldBe 0L
            amount(Material.SAND) shouldBe 4
            saves shouldBe 2
            box().pending shouldBe null
        }
    }

    test("when network saving is unavailable the player never sees a speculative item") {
        withDelivery {
            credit(ItemStack(Material.SAND))
            allowSave = false
            delivery.collect(player)
            drain()
            amount(Material.SAND) shouldBe 0
            box().pending shouldBe null
            count() shouldBe 1L
            saves shouldBe 0
        }
    }

    test("an ordinary save racing the automatic preflight retries only once, without an early reservation") {
        withDelivery {
            credit(ItemStack(Material.SAND, 3))
            allowSave = false
            delivery.schedule(player)
            scheduler.tick(20)
            drain()
            box().pending shouldBe null
            messages shouldBe emptyList()
            failures shouldBe emptyList()
            allowSave = true
            scheduler.tick(20)
            drain()
            saves shouldBe 1
            count() shouldBe 0L
            amount(Material.SAND) shouldBe 3

            credit(ItemStack(Material.SAND, 2))
            allowSave = false
            delivery.schedule(player)
            repeat(2) { scheduler.tick(20); drain() }
            messages.last() shouldBe ("unavailable" to 0L)
            allowSave = true
            scheduler.tick(200)
            drain()
            saves shouldBe 1
            count() shouldBe 2L
            failures shouldBe emptyList()
        }
    }

    test("new deposits survive an in-flight settlement and a quit after persistence") {
        withDelivery {
            credit(ItemStack(Material.SAND, 2))
            val acknowledgement = CompletableFuture<Unit>()
            delayedSave = acknowledgement
            delivery.collect(player)
            drain()
            amount(Material.SAND) shouldBe 2
            credit(ItemStack(Material.SAND, 3))
            delivery.interrupt(player.uniqueId)
            session = null
            acknowledgement.complete(Unit)
            drain()
            box().pending shouldBe null
            count() shouldBe 3L
            session = player
            delivery.collect(player)
            drain()
            count() shouldBe 0L
            amount(Material.SAND) shouldBe 5
        }
    }

    test("an owner returning after expiry sees the notice once even without an active project") {
        withDelivery {
            credit(ItemStack(Material.SAND, 7))
            store.update(player.uniqueId) { it.expire(1_800_000_000_000L, 1_700_000_000_000L) }
            delivery.schedule(player)
            scheduler.tick(20)
            drain()
            box().expiredNotice shouldBe 0L
            delivery.collect(player)
            messages shouldBe listOf("expired" to 7L, "empty" to 0L)
            saves shouldBe 0
        }
    }
})

private fun withDelivery(run: DeliveryFixture.() -> Unit) =
    failOnUnsupportedMockBukkitOperation {
        MockBukkitTestRuntime.open().use { paper -> DeliveryFixture(paper.server.addPlayer("ReturnOwner")).use(run) }
    }

private class DeliveryFixture(val player: Player) : AutoCloseable {
    private val worker = BoundedAsyncExecutor("builder-return-test")
    val scheduler = TestTaskScheduler()
    private val scope = LifecycleTaskScope(scheduler)
    val store = BuilderReturnStore(Files.createTempDirectory("builder-claim"))
    val messages = mutableListOf<Pair<String, Long>>()
    val failures = mutableListOf<Throwable>()
    var session: Player? = player
    var synced = true
    var token: UUID? = null
    var allowSave = true
    var failSave = false
    var delayedSave: CompletableFuture<Unit>? = null
    var saves = 0

    val delivery = BuilderReturnDelivery(store, scope, worker, object : BuilderReturnPersistence {
        override fun ready(player: Player) = synced
        override fun beforeReservation(player: Player) = { allowSave }
        override fun receipt(player: Player) = token
        override fun persist(player: Player, token: UUID): CompletableFuture<Unit> {
            this@DeliveryFixture.token = token
            saves++
            return if (failSave) CompletableFuture.failedFuture(IllegalStateException("unknown outcome"))
            else delayedSave ?: CompletableFuture.completedFuture(Unit)
        }
    }, { session }, { true }, { _, key, count -> messages.add(key to count) }, { _, failure -> failures.add(failure) })

    fun credit(vararg items: ItemStack) {
        val project = UUID.randomUUID()
        BuilderItemCodec.aggregate(items.toList()).forEachIndexed { index, item ->
            store.update(player.uniqueId) { it.credit(project, index, item, 1_700_000_000_000L) }
        }
    }
    fun box() = checkNotNull(store.current(player.uniqueId))
    fun count() = delivery.count(player.uniqueId)
    fun amount(type: Material) = player.inventory.storageContents.filterNotNull().filter { it.type == type }.sumOf { it.amount }
    fun drain() {
        repeat(5) {
            worker.submit { Unit }.get(5, TimeUnit.SECONDS)
            scheduler.executeAll()
        }
    }

    override fun close() {
        delivery.close()
        scope.close()
        worker.closeAsync().get(5, TimeUnit.SECONDS)
    }
}
