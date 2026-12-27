package ru.arc.buildertools

import java.util.UUID

/** Retain the full cooldown history, but walk only unfinished IDs on each heartbeat. */
internal class BuilderConstructionProjectIndex(
    private val worldAvailable: (UUID) -> Boolean = { true },
) {
    private val records = linkedMapOf<UUID, BuilderConstructionProjectRecord>()
    private val unfinished = linkedSetOf<UUID>()
    val history: Map<UUID, BuilderConstructionProjectRecord> get() = records
    val unfinishedCount: Int get() = unfinished.count { available(records.getValue(it)) }
    val unavailableCount: Int get() = unfinished.size - unfinishedCount
    fun firstUnfinished() = unfinished.asSequence().map(records::getValue).firstOrNull(::available)

    fun available(record: BuilderConstructionProjectRecord): Boolean =
        worldAvailable(record.plan.changes.first().position.worldId)

    fun hasCurrent(owner: UUID): Boolean = unfinished.any { id ->
        val record = records.getValue(id)
        record.playerId == owner && available(record)
    }

    fun install(record: BuilderConstructionProjectRecord) {
        records[record.projectId] = record
        if (record.terminal) unfinished.remove(record.projectId) else unfinished.add(record.projectId)
    }

    // Take the same ordered snapshot before callbacks can install further durable transitions.
    fun candidates(eligible: (BuilderConstructionProjectRecord) -> Boolean): List<BuilderConstructionProjectRecord> =
        if (unfinished.isEmpty()) emptyList() else unfinished.mapNotNull {
            records.getValue(it).takeIf { record -> available(record) && eligible(record) }
        }
}

/**
 * Separates the scheduler heartbeat from the throughput policy for pure world
 * batches. Durable resource stages must stay eligible on every heartbeat.
 */
internal object BuilderConstructionCadencePolicy {
    const val TIMER_PERIOD_TICKS: Long = 1L

    fun shouldRun(
        record: BuilderConstructionProjectRecord,
        schedulerTick: Long,
        pureBatchPeriodTicks: Long,
    ): Boolean {
        require(schedulerTick >= 0L) { "Builder construction scheduler tick must be non-negative" }
        require(pureBatchPeriodTicks >= 1L) { "Builder pure batch period must be positive" }
        if (!isPureBatchCandidate(record)) return true
        return schedulerTick % pureBatchPeriodTicks == 0L
    }

    private fun isPureBatchCandidate(record: BuilderConstructionProjectRecord): Boolean {
        if (record.state != BuilderConstructionProjectState.ACTIVE &&
            record.state != BuilderConstructionProjectState.WORLD_PREPARED
        ) {
            return false
        }
        val step = record.steps.getOrNull(record.cursor) ?: return false
        return step.requiredMaterial == null && step.output == null
    }
}
