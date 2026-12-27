package ru.arc.buildertools

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import ru.arc.persistence.DurableRecordJournal
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** The claim keeps its portion in stock until the exact native receipt is acknowledged. */
internal data class BuilderReturnClaim(
    val token: UUID,
    val items: List<BuilderItemAmount>,
) {
    val count get() = items.sumOf { it.amount.toLong() }
}

/** Durable before the cursor commit, invisible to both withdrawals and expiry until it advances. */
internal data class BuilderReturnDeposit(val cursor: Int, val item: BuilderItemAmount, val at: Long)

internal data class BuilderReturnBox(
    val owner: UUID,
    val revision: Long = 0,
    val through: Map<UUID, Int> = emptyMap(),
    val staged: Map<UUID, BuilderReturnDeposit> = emptyMap(),
    val stock: List<BuilderItemAmount> = emptyList(),
    val pending: BuilderReturnClaim? = null,
    val lastCredit: Long = 0L,
    val lastPresence: Long = 0L,
    val expiredNotice: Long = 0L,
    val schema: Int = 1,
) {
    val count: Long get() = stock.sumOf { it.amount.toLong() }

    fun validated() = apply {
        requireNotNull(owner)
        require(schema == 1 && revision >= 0 && lastCredit >= 0 && lastPresence >= 0 && expiredNotice >= 0)
        require(through.values.all { it in 0 until BuilderPlan.ABSOLUTE_MAX_CHANGES })
        staged.forEach { (id, entry) ->
            require(entry.cursor in 0 until BuilderPlan.ABSOLUTE_MAX_CHANGES &&
                entry.cursor > (through[id] ?: -1) && entry.at > 0)
            entry.item.validated()
        }
        require(stock.isEmpty() || lastCredit > 0 && through.isNotEmpty())
        stock.forEach { it.validated() }
        pending?.let {
            requireNotNull(it.token)
            require(it.items.size in 1..36)
            it.items.forEach { item -> item.validated() }
            subtract(stock, it.items)
        }
    }

    /** Replaying a project commit must not replenish an already claimed or expired item. */
    fun credit(project: UUID, cursor: Int, item: BuilderItemAmount, now: Long): BuilderReturnBox {
        val last = through[project] ?: -1
        if (last == cursor) return this
        require(cursor > last) { "Construction return moved backwards" }
        item.validated()
        val contents = stock.toMutableList()
        val match = contents.indexOfFirst { it.sameKind(item) && it.amount <= 1_000_000 - item.amount }
        if (match < 0) contents += item
        else contents[match] = item.copy(amount = contents[match].amount + item.amount)
        return copy(through = through + (project to cursor), stock = contents, lastCredit = maxOf(now, lastCredit))
    }

    fun reserve(claim: BuilderReturnClaim): BuilderReturnBox {
        require(pending == null)
        return copy(pending = claim).validated()
    }

    fun post(project: UUID, entry: BuilderReturnDeposit): BuilderReturnBox {
        require(staged[project] == entry)
        return credit(project, entry.cursor, entry.item, entry.at).copy(staged = staged - project)
    }

    fun settle(token: UUID, delivered: Boolean): BuilderReturnBox {
        val claim = requireNotNull(pending)
        require(claim.token == token) { "Wrong construction return receipt" }
        return copy(stock = if (delivered) subtract(stock, claim.items) else stock, pending = null)
    }

    fun mayExpire(now: Long): Boolean =
        pending == null && stock.isNotEmpty() && lastPresence <= now - RETENTION_MILLIS

    fun expire(now: Long, lastNetworkPresence: Long): BuilderReturnBox {
        if (!mayExpire(now) || lastNetworkPresence !in 1..(now - RETENTION_MILLIS)) return this
        return copy(stock = emptyList(), expiredNotice = Math.addExact(expiredNotice, count))
    }

    companion object {
        val RETENTION_MILLIS: Long = TimeUnit.DAYS.toMillis(30)

        private fun BuilderItemAmount.sameKind(other: BuilderItemAmount) =
            materialKey == other.materialKey && itemBase64 == other.itemBase64

        private fun subtract(stock: List<BuilderItemAmount>, items: List<BuilderItemAmount>): List<BuilderItemAmount> {
            val left = stock.toMutableList()
            for (item in items) {
                val index = left.indexOfFirst { it.sameKind(item) && it.amount >= item.amount }
                require(index >= 0) { "Construction return exceeds available stock" }
                val quantity = left[index].amount - item.amount
                if (quantity == 0) left.removeAt(index) else left[index] = item.copy(amount = quantity)
            }
            return left
        }
    }
}

/**
 * All mutations and disk access run on the existing single storage worker. Paper reads
 * immutable, verified snapshots only. Separate accounts keep completed/cancelled jobs
 * claimable without relaxing the project journal's terminal-state rules.
 */
internal class BuilderReturnStore(
    dataRoot: Path,
    gson: Gson = GsonBuilder().disableHtmlEscaping().create(),
) {
    private val files by lazy {
        DurableRecordJournal(
            root = dataRoot, relativeDirectory = Path.of("data", "builder-construction-returns"),
            maxRecordBytes = 32L * 1024 * 1024,
            encode = { box: BuilderReturnBox -> gson.toJson(box).toByteArray(Charsets.UTF_8) },
            decode = { data -> gson.fromJson(data.toString(Charsets.UTF_8), BuilderReturnBox::class.java) },
            validate = { it.validated() },
        )
    }

    private val loaded = ConcurrentHashMap<UUID, BuilderReturnBox>()
    // The durable project journal is the second half of a deposit. Fold its proof into
    // the next owner write, avoiding a third fsync for each block of displaced terrain.
    private val posted = mutableMapOf<UUID, BuilderReturnDeposit>()
    private val unavailable = ConcurrentHashMap.newKeySet<UUID>()
    val unavailableCount get() = unavailable.size
    val pendingCount get() = loaded.values.count { it.pending != null }
    val stagedCount get() = loaded.values.sumOf { it.staged.size }
    val occupiedCount get() = loaded.values.count { it.stock.isNotEmpty() }
    fun available(owner: UUID) = owner !in unavailable
    fun current(owner: UUID): BuilderReturnBox? = loaded[owner]

    fun load() {
        Files.list(files.directory).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".json") }.forEach { path ->
                val key = path.fileName.toString().removeSuffix(".json")
                val id = try { UUID.fromString(key) } catch (_: IllegalArgumentException) { return@forEach }
                try {
                    require(key == id.toString())
                    val data = checkNotNull(files.loadOrNull(key))
                    require(data.owner == id)
                    loaded[id] = data
                } catch (_: Exception) {
                    // Preserve the damaged account; never replace it with an empty one.
                    unavailable.add(id)
                }
            }
        }
    }

    fun expirable(now: Long, limit: Int, after: UUID?): List<BuilderReturnBox> =
        loaded.values.asSequence().filter { available(it.owner) && it.mayExpire(now) && (after == null || it.owner > after) }
            .sortedBy { it.owner }.take(limit).toList()

    fun stage(record: BuilderConstructionProjectRecord, now: Long) {
        require(record.state == BuilderConstructionProjectState.OUTPUT_PENDING)
        val output = requireNotNull(record.pendingOutput)
        require(record.pendingResourceMutation == null && record.steps[record.cursor].output == output)
        val id = record.projectId
        update(record.playerId) { box ->
            val entry = box.staged[id]
            when {
                entry != null -> {
                    require(entry.cursor == record.cursor && entry.item == output)
                    box
                }
                box.through[id] == record.cursor -> box
                else -> box.copy(staged = box.staged + (id to BuilderReturnDeposit(record.cursor, output, now)))
            }
        }
    }

    /** Called with an actual committed/read-back project, never a proposed transition. */
    @Synchronized
    fun confirm(record: BuilderConstructionProjectRecord) {
        val box = loaded[record.playerId] ?: return
        val id = record.projectId
        val entry = box.staged[id] ?: return
        if (record.cursor <= entry.cursor) return
        if (record.steps.getOrNull(entry.cursor)?.output != entry.item) {
            unavailable.add(box.owner)
            return
        }
        loaded[box.owner] = box.post(id, entry)
        posted[id] = entry
    }

    /** Compare against the actual durable version, including any claim or deposits arriving in flight. */
    @Synchronized
    fun update(owner: UUID, change: (BuilderReturnBox) -> BuilderReturnBox): BuilderReturnBox {
        check(available(owner)) { "Construction return account quarantined" }
        val key = owner.toString()
        val previous = files.loadOrNull(key)
        check(previous?.owner == owner || previous == null && owner !in loaded.keys)
        var before = previous ?: BuilderReturnBox(owner)
        for ((id, entry) in before.staged) if (posted[id] == entry) before = before.post(id, entry)
        val proposed = change(before)
        require(proposed.owner == owner)
        if (before == proposed) {
            if (previous != null) loaded[owner] = before
            return before
        }
        val next = proposed.copy(revision = Math.addExact(before.revision, 1L)).validated()
        val durable = try {
            files.commit(key, next).also { check(it == next) }
        } catch (write: Exception) {
            val actual = try { files.loadOrNull(key) } catch (read: Exception) {
                unavailable += owner
                write.addSuppressed(read)
                throw write
            }
            if (actual != next) {
                if (actual != previous) unavailable += owner
                throw write
            }
            actual
        }
        previous?.staged?.forEach { (id, entry) -> posted.remove(id, entry) }
        loaded[owner] = durable
        return durable
    }
}
