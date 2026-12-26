package ru.arc.buildertools

import org.bukkit.Bukkit
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import ru.arc.util.Logging.warn
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.CancellationException

/** Main-thread adapter. CoreProtect owns its queue and database writes. */
internal class BuilderCoreProtectBridge(
    private val api: Any,
    private val capture: (Block) -> BlockState = Block::getState,
    private val providerReady: () -> Boolean,
) {
    private val enabled = api.javaClass.getMethod("isEnabled")
    private val removal = api.javaClass.getMethod("logRemoval", String::class.java, BlockState::class.java)
    private val placement = api.javaClass.getMethod("logPlacement", String::class.java, BlockState::class.java)

    var removals = 0L
        private set
    var placements = 0L
        private set
    var failures = 0L
        private set
    private var lastWarningNanos = 0L

    val ready: Boolean
        get() = call({ rejected("availability", it) }) { providerReady() && enabled.invoke(api) == true }

    fun begin(user: String, target: Block) = Change(user, target)

    /**
     * Keep only the state represented by accepted events. On a partial rejection, recording
     * the compensated world again restores exactly the missing half of the history.
     */
    inner class Change(private val user: String, private val target: Block) {
        private fun snapshot() = if (target.type.isAir) null else capture(target)

        private var recorded = snapshot()

        fun record(): Boolean {
            val old = recorded
            val actual = snapshot()
            if (old?.type == actual?.type && old?.blockData?.asString == actual?.blockData?.asString) return true
            if (old != null) {
                if (!submit(removal, user, old)) return false
                removals++
                recorded = null
            }
            if (actual != null) {
                if (!submit(placement, user, actual)) return false
                placements++
                recorded = actual
            }
            return true
        }
    }

    private fun submit(method: Method, user: String, state: BlockState): Boolean =
        call({ rejected(method.name, it) }) {
            if (providerReady() && enabled.invoke(api) == true && method.invoke(api, user, state) == true) true
            else rejected(method.name, null)
        }

    private fun rejected(action: String, cause: Throwable?): Boolean {
        failures++
        val now = System.nanoTime()
        if (failures == 1L || now - lastWarningNanos >= 60_000_000_000L) {
            lastWarningNanos = now
            warn("Builder-tools CoreProtect {} failed ({}), total={}", action, cause?.javaClass?.simpleName ?: "rejected", failures)
        }
        return false
    }

    companion object {
        fun resolve(): BuilderCoreProtectBridge? {
            val plugin = Bukkit.getPluginManager().getPlugin("CoreProtect")?.takeIf { it.isEnabled } ?: return null
            return call({ warn("Builder-tools could not bind CoreProtect API: {}", it.javaClass.simpleName); null }) {
                val api = plugin.javaClass.getMethod("getAPI").invoke(plugin)
                // CE 25.0 can return true from the API even after its consumer has halted.
                val halted = if (plugin.pluginMeta.version == "25.0" && api.javaClass.getMethod("APIVersion").invoke(api) == 13) {
                    Class.forName("net.coreprotect.consumer.Consumer", false, api.javaClass.classLoader)
                        .getMethod("isPersistenceHalted")
                } else null
                BuilderCoreProtectBridge(api) { plugin.isEnabled && halted?.invoke(null) != true }
            }
        }

        private inline fun <T> call(failed: (Throwable) -> T, block: () -> T): T = try {
            block()
        } catch (failure: Exception) {
            val cause = (failure as? InvocationTargetException)?.targetException ?: failure
            if (cause is Error && cause !is LinkageError || cause is CancellationException) throw cause
            if (cause is InterruptedException) {
                Thread.currentThread().interrupt()
                throw cause
            }
            failed(cause)
        } catch (failure: LinkageError) {
            failed(failure)
        }
    }
}
