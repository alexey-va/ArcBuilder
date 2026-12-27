package ru.arc.buildertools

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import redis.clients.jedis.Jedis
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.paper.api.ArcRedisService
import ru.arc.paper.api.ArcRedisSettings
import ru.arc.paper.redis.PaperRedisServiceProvider
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.redis.RedisWire
import ru.arc.redis.activity.PlayerActivityStore
import ru.arc.testing.containers.RedisTestService
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class BuilderReturnActivityIntegrationTest : StringSpec({
    "fresh Velocity frames and ordered hash reads use the existing Paper provider and leave its peer intact" {
        RedisTestService.start().use { redis ->
            MockBukkitTestRuntime.open().use { paper ->
                val host = paper.createSimplePlugin("ArcHost")
                PaperRedisServiceProvider(host).use { provider ->
                    val service = checkNotNull(host.server.servicesManager.load(ArcRedisService::class.java))
                    val settings = ArcRedisSettings(redis.endpoint.host, redis.endpoint.port, null, null)
                    provider.configurePrimary(settings, "survival")
                    service.acquirePrimary("ARC").use { peer ->
                        peer.registerChannelUnique("arc.proxy_player_list") { _, _, _ -> }
                        Jedis(settings.host, settings.port).use { proxy ->
                            BoundedAsyncExecutor("builder-return-check", protectJvmShutdown = false).use { worker ->
                                val now = 1_800_000_000_000L
                                val history = BuilderReturnTelemetry({ true }) { request ->
                                    CompletableFuture.completedFuture(builderReturnTelemetryPage(request, now))
                                }
                                BuilderReturnActivity(service, worker, { history }) { now }.use { source ->
                                    verifyActivityOnRedis(source, proxy, now, service)
                                }
                            }
                        }
                        service.diagnostics().activeLeases shouldBe 1
                        peer.channels() shouldBe setOf("arc.proxy_player_list")
                        peer.isSubscriptionActive() shouldBe true
                    }
                }
            }
        }
    }
})

private fun verifyActivityOnRedis(source: BuilderReturnActivity, proxy: Jedis, now: Long, service: ArcRedisService) {
    val owner = UUID.randomUUID()
    val other = UUID.randomUUID()
    val cutoff = now - TimeUnit.DAYS.toMillis(30)
    val activity = PlayerActivityStore.REDIS_KEY
    val ingress = "arc.proxy_ingress_sessions.v1"
    val channel = "arc.proxy_player_list"
    val transfer = """[{"uuid":"$owner","username":"Builder","server":"","joinTime":$now}]"""

    fun <T> publishUntil(result: CompletableFuture<T>, roster: String, origin: String = "proxy"): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        // The real provider reconciles subscriptions asynchronously. Publish as Velocity would
        // until the new lease has seen its own frame, without relying on fixed startup timing.
        while (!result.isDone && System.nanoTime() < deadline) {
            proxy.publish(channel, RedisWire.encode(origin, roster))
            Thread.sleep(30)
        }
        return result.get(2, TimeUnit.SECONDS)
    }

    fun checkPresence(roster: String, origin: String = "proxy"): Map<UUID, Long> =
        publishUntil(source.absent(listOf(owner, other)), roster, origin)

    val original = mapOf("_coverage_started_at" to "${cutoff - 100}", "$owner" to "$cutoff", "$other" to "$now")
    proxy.hset(activity, original)
    checkPresence("[]") shouldBe mapOf(owner to cutoff)
    checkPresence("[]", origin = "spawn") shouldBe emptyMap()
    checkPresence(transfer) shouldBe emptyMap()
    val activeSession = "${now + 30_000}:${UUID.randomUUID()}"
    proxy.hset(ingress, "$owner", activeSession)
    checkPresence("[]") shouldBe emptyMap()
    proxy.hget(ingress, "$owner") shouldBe activeSession
    proxy.hgetAll(activity) shouldBe original
    proxy.hdel(ingress, "$owner")
    checkPresence("[]") shouldBe mapOf(owner to cutoff)
    val guard = checkNotNull(publishUntil(source.guard(listOf(owner)), "[]"))
    guard.use {
        service.diagnostics().activeLeases shouldBe 2
        it.lastSeen(owner) shouldBe cutoff
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (it.lastSeen(owner) != null && System.nanoTime() < deadline) {
            proxy.publish(channel, RedisWire.encode("proxy", transfer))
            Thread.sleep(30)
        }
        it.lastSeen(owner) shouldBe null
    }
    guard.lastSeen(owner) shouldBe null
    service.diagnostics().activeLeases shouldBe 1
    proxy.hset(activity, "$owner", "$now")
    checkPresence("[]") shouldBe emptyMap()
}
