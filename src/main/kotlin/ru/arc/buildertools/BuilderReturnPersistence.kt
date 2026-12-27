package ru.arc.buildertools

import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.ARC
import ru.arc.core.BoundedAsyncExecutor
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * Paper-thread boundary. The caller has already reserved [persist]'s token and verified the
 * complete inventory change in this turn. An absent receipt is never proof of non-delivery.
 * A matching receipt allows another save of the current inventory, never another insertion.
 */
internal interface BuilderReturnPersistence : AutoCloseable {
    fun ready(player: Player): Boolean
    /** A successfully synchronized newcomer can build before the first durable return checkpoint. */
    fun inventoryReady(player: Player): Boolean = ready(player)
    fun receipt(player: Player): UUID?
    /** Capture on Paper and call the detached check on the profile worker before reserving. */
    fun beforeReservation(player: Player): () -> Boolean = { true }
    fun persist(player: Player, token: UUID): CompletableFuture<Unit>
    override fun close() {}

    companion object {
        fun create(
            plugin: JavaPlugin,
            worker: BoundedAsyncExecutor,
            requireHuskSync: Boolean = false,
        ): BuilderReturnPersistence {
            val provider = plugin.server.pluginManager.getPlugin("HuskSync")
            if (provider == null) {
                if (requireHuskSync) return unavailable(plugin, "required plugin missing")
                return BuilderReturnPersistenceLocal(plugin, worker)
            }
            // A disabled or incompatible provider on a shared-inventory server must not
            // silently turn its independent local playerdata into an acknowledgement.
            return try {
                check(provider.isEnabled)
                Class.forName("net.william278.husksync.api.BukkitHuskSyncAPI", false, plugin.javaClass.classLoader)
                bindBuilderReturnHuskSync(plugin, provider, worker, checkNotNull(ARC.serverName))
            } catch (failure: Exception) {
                unavailable(plugin, failure.javaClass.simpleName)
            } catch (failure: LinkageError) {
                unavailable(plugin, failure.javaClass.simpleName)
            }
        }

        private fun unavailable(plugin: JavaPlugin, reason: String): BuilderReturnPersistence {
            plugin.logger.warning("Construction inventory unavailable until HuskSync is ready and ArcBuilder is reloaded ($reason)")
            return object : BuilderReturnPersistence {
                override fun ready(player: Player) = false
                override fun receipt(player: Player): UUID? = null
                override fun beforeReservation(player: Player): () -> Boolean = { false }
                override fun persist(player: Player, token: UUID) =
                    CompletableFuture.failedFuture<Unit>(IllegalStateException("HuskSync is unavailable"))
            }
        }
    }
}

/** Recheck the native connection and provider even for a previously accepted journal entry. */
internal abstract class BuilderReturnPersistenceSession(
    protected val plugin: Plugin,
    private val provider: Plugin?,
) : BuilderReturnPersistence {
    private val server = plugin.server
    private var closed = false

    protected abstract fun read(player: Player): UUID?
    protected abstract fun save(player: Player, token: UUID): CompletableFuture<Unit>

    protected open fun profileReady(player: Player) = true
    protected open fun canReturn(player: Player) = true

    final override fun inventoryReady(player: Player) = try {
        !closed && server.isPrimaryThread && plugin.isEnabled && player.isOnline && !player.isDead &&
            server.getPlayer(player.uniqueId) === player && server.pluginManager.getPlugin("HuskSync") === provider &&
            provider?.isEnabled != false && profileReady(player)
    } catch (_: RuntimeException) {
        false
    } catch (_: LinkageError) {
        false
    }

    protected fun current(player: Player) = inventoryReady(player) && canReturn(player)

    final override fun ready(player: Player): Boolean = try {
        if (!current(player)) false else {
            read(player) // An unrecognized marker stops only this account.
            true
        }
    } catch (_: RuntimeException) {
        false
    } catch (_: LinkageError) {
        false
    }

    final override fun receipt(player: Player): UUID? {
        check(current(player)) { "Construction return session retired" }
        return read(player)
    }

    final override fun persist(player: Player, token: UUID): CompletableFuture<Unit> = try {
        check(current(player)) { "Construction return session retired" }
        save(player, token)
    } catch (failure: Exception) {
        CompletableFuture.failedFuture(failure)
    } catch (failure: LinkageError) {
        CompletableFuture.failedFuture(failure)
    }

    override fun close() { closed = true }
}

internal fun builderReturnUuid(value: String): UUID {
    require(value.length == 36) { "Invalid construction return receipt" }
    return UUID.fromString(value).also {
        require(it.toString() == value) { "Invalid construction return receipt" }
    }
}
