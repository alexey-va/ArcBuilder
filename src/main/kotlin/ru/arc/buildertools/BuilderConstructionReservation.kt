package ru.arc.buildertools

import java.util.UUID

/** A construction owns its claim until the normal completion finalizer or a proven cancellation. */
internal enum class BuilderConstructionReservation {
    OTHER_OPERATION,
    HOLD,
    RELEASE,
    CONSUME,
    ;

    companion object {
        fun resolve(
            serverName: String,
            instance: BuilderBookInstance,
            project: BuilderConstructionProjectRecord?,
            legacyPlan: BuilderPlan?,
        ): BuilderConstructionReservation {
            // MySQL can match a differently cased server name. Ledger scopes are exact.
            if (instance.status != BuilderBookInstanceStatus.RESERVED || instance.reservationServer != serverName ||
                instance.reservationOperationId == null || instance.reservationPlayerId != instance.ownerId
            ) return HOLD
            fun matches(plan: BuilderPlan) =
                plan.id == instance.reservationOperationId && plan.playerId == instance.ownerId &&
                    plan.bookInstanceId == instance.instanceId && plan.bookBlueprintId == instance.blueprintId &&
                    plan.bookInstanceGeneration == instance.generation

            if (legacyPlan != null && !matches(legacyPlan)) return HOLD
            if (project == null) return OTHER_OPERATION
            if (legacyPlan != null || project.state != BuilderConstructionProjectState.CANCELLED ||
                project.projectId != instance.reservationOperationId || project.playerId != instance.ownerId ||
                !matches(project.plan) || project.pendingResourceMutation != null
            ) return HOLD
            // Old CANCELLED records have no proof of debit. Cursor zero is possible on both sides of activation.
            return when (project.bookDebited) {
                true -> CONSUME
                false -> if (project.cursor == 0) RELEASE else HOLD
                null -> HOLD
            }
        }
    }
}

/** Paper-thread startup scan. Claims admitted while the SQL snapshot is in flight have a live owner. */
internal class BuilderBookReservationScan {
    private var started = false
    private var live: MutableSet<UUID>? = null

    fun begin(registryReady: Boolean, recovering: Boolean): Boolean {
        if (started || !registryReady || recovering) return false
        started = true
        live = mutableSetOf()
        return true
    }

    fun noteLive(operationId: UUID) {
        live?.add(operationId)
    }

    fun finish(): Set<UUID> = checkNotNull(live).also { live = null }
}
