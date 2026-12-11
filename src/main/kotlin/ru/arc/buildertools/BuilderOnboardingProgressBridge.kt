package ru.arc.buildertools

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.ServicePriority
import ru.arc.util.Logging.warn
import ru.ruscrafting.onboarding.api.OnboardingBuildProgressService
import ru.ruscrafting.onboarding.api.OnboardingBuildProgressService.Stage
import ru.ruscrafting.onboarding.api.OnboardingBuildStatusService
import ru.ruscrafting.onboarding.api.OnboardingBuildStatusService.Snapshot
import ru.ruscrafting.onboarding.api.OnboardingBuildStatusService.State
import java.util.UUID

/** Main-thread optional quest integration; its persistence failure never undoes a build. */
internal object BuilderOnboardingProgressBridge {
    fun opened(playerId: UUID, location: Location) {
        val world = location.world ?: return
        record(playerId, Stage.BOOK_OPENED, world.name, location.blockX, location.blockZ)
    }

    fun started(plan: BuilderPlan) = recordPlan(plan, Stage.BUILD_STARTED)

    fun completed(plan: BuilderPlan) = recordPlan(plan, Stage.BUILD_COMPLETED)

    fun started(project: BuilderConstructionProjectRecord) = recordProject(project, Stage.BUILD_STARTED)

    fun completed(project: BuilderConstructionProjectRecord) = recordProject(project, Stage.BUILD_COMPLETED)

    fun registerStatusIfAvailable(
        plugin: Plugin,
        loadedProject: (UUID) -> BuilderConstructionProjectRecord?,
    ): AutoCloseable? {
        // Older ARC hosts have the progress API but do not yet own the status type.
        try {
            Class.forName("ru.ruscrafting.onboarding.api.OnboardingBuildStatusService", false, javaClass.classLoader)
        } catch (_: ClassNotFoundException) {
            return null
        }
        return BuilderOnboardingBuildStatus.register(plugin, loadedProject)
    }

    fun record(
        playerId: UUID,
        stage: Stage,
        worldName: String,
        blockX: Int,
        blockZ: Int,
        operationId: String? = null,
    ) {
        runCatching {
            check(Bukkit.isPrimaryThread()) { "Builder onboarding observations require the Paper thread" }
            Bukkit.getServicesManager().load(OnboardingBuildProgressService::class.java)
                ?.record(playerId, stage, worldName, blockX, blockZ, operationId)
                ?.whenComplete { _, failure ->
                    if (failure != null) failed(playerId, stage, operationId, failure)
                }
        }.onFailure { failure -> failed(playerId, stage, operationId, failure) }
    }

    private fun recordPlan(plan: BuilderPlan, stage: Stage) {
        if (plan.kind != BuilderPlanKind.BUILD_BOOK) return
        val anchor = plan.changes.firstOrNull()?.position ?: return
        recordAt(plan.playerId, stage, anchor, plan.id)
    }

    private fun recordProject(project: BuilderConstructionProjectRecord, stage: Stage) {
        val anchor = project.onboardingAnchor() ?: return
        recordAt(project.playerId, stage, anchor, project.projectId)
    }

    private fun recordAt(playerId: UUID, stage: Stage, anchor: BuilderBlockPos, operationId: UUID) {
        runCatching {
            check(Bukkit.isPrimaryThread()) { "Builder onboarding anchors require the Paper thread" }
            val world = requireNotNull(Bukkit.getWorld(anchor.worldId)) { "Builder onboarding world is unavailable: ${anchor.worldId}" }
            record(playerId, stage, world.name, anchor.x, anchor.z, operationId.toString())
        }.onFailure { failure -> failed(playerId, stage, operationId.toString(), failure) }
    }

    private fun failed(playerId: UUID, stage: Stage, operationId: String?, failure: Throwable) {
        warn("Builder onboarding observation failed: player={}, stage={}, operation={}", playerId, stage, operationId, failure)
    }
}

private object BuilderOnboardingBuildStatus {
    fun register(plugin: Plugin, loadedProject: (UUID) -> BuilderConstructionProjectRecord?): AutoCloseable {
        val services = plugin.server.servicesManager
        val provider = OnboardingBuildStatusService { playerId, operationId ->
            check(Bukkit.isPrimaryThread()) { "Builder onboarding status requires the Paper thread" }
            loadedProject(operationId)?.takeIf { it.playerId == playerId }?.snapshot()
        }
        services.register(OnboardingBuildStatusService::class.java, provider, plugin, ServicePriority.Normal)
        return AutoCloseable { services.unregister(OnboardingBuildStatusService::class.java, provider) }
    }

    private fun BuilderConstructionProjectRecord.snapshot(): Snapshot? {
        val anchor = onboardingAnchor() ?: return null
        val world = Bukkit.getWorld(anchor.worldId) ?: return null
        val status = when (state) {
            BuilderConstructionProjectState.WAITING_MATERIALS -> State.WAITING_MATERIALS
            BuilderConstructionProjectState.WAITING_OUTPUT_SPACE -> State.WAITING_OUTPUT_SPACE
            BuilderConstructionProjectState.PAUSED -> State.PAUSED
            BuilderConstructionProjectState.RECOVERY_REQUIRED -> State.RECOVERY_REQUIRED
            BuilderConstructionProjectState.COMPLETED -> if (completionFinalizedAtMillis == null) State.ACTIVE else State.COMPLETED
            BuilderConstructionProjectState.CANCELLED -> State.CANCELLED
            BuilderConstructionProjectState.PREPARED,
            BuilderConstructionProjectState.ACTIVE,
            BuilderConstructionProjectState.INPUT_PREPARED,
            BuilderConstructionProjectState.WORLD_PREPARED,
            BuilderConstructionProjectState.OUTPUT_PENDING,
            BuilderConstructionProjectState.DELIVERING_OUTPUT -> State.ACTIVE
        }
        return Snapshot(status, world.name, anchor.x, anchor.z)
    }
}

private fun BuilderConstructionProjectRecord.onboardingAnchor(): BuilderBlockPos? =
    if (instantBuildRequestedBy == null) siteAnchor ?: plan.changes.firstOrNull()?.position else null
