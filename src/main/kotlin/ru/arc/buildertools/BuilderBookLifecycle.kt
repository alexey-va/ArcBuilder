package ru.arc.buildertools

import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import ru.arc.ARC
import ru.arc.autobuild.BuildBookCodec
import ru.arc.autobuild.BuildBookData
import ru.arc.autobuild.BuildBookItems
import ru.arc.autobuild.BuildBookTransform
import ru.arc.autobuild.BuildingManager
import ru.arc.autobuild.Building
import ru.arc.autobuild.PlayerBuildBookStore
import ru.arc.autobuild.PreviewTransformUpdateResult
import ru.arc.core.LifecycleTaskScope
import ru.arc.hooks.HookRegistry
import ru.arc.onetime.OneTimeUseClaim
import ru.arc.onetime.OneTimeUseClaimResult
import ru.arc.onetime.OneTimeUseCommitResult
import ru.arc.paper.player.PaperOfflinePlayerData
import ru.arc.sql.SqlRuntime
import ru.arc.text.LocalizedMiniMessage
import ru.arc.observability.StructuredDebugLine
import ru.arc.util.Logging.error
import ru.arc.util.Logging.info
import ru.arc.util.Logging.warn
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal class BuilderUserFailure(
    val path: String,
    val values: Map<String, Component> = emptyMap(),
    val diagnostic: BuilderActionRejection? = null,
) : RuntimeException(path)

internal interface BuilderBookLifecycleHost {
    fun ensureOperationalContext(player: Player)
    fun ensureCopyPermission(player: Player)
    fun currentClipboard(playerId: UUID): BuilderClipboard?
    fun currentSelection(player: Player): BuilderSelection?
    fun currentSelectionPoints(player: Player): BuilderSelectionPoints
    fun startJournaledOperation(player: Player, plan: BuilderPlan, plannedMode: GameMode)
    fun localJournalRecord(operationId: UUID): BuilderJournalRecord?
    fun localConstructionProject(operationId: UUID): BuilderConstructionProjectRecord?
    fun awaitingPlayerRecovery(operationId: UUID): Boolean
    fun recoveryInProgress(): Boolean
    fun send(player: Player, path: String, values: Map<String, Component> = emptyMap())
}

internal fun interface BuilderBookSchematicVerifier {
    fun matches(data: BuildBookData, building: Building): Boolean
}

internal object PlayerBuildBookSchematicVerifier : BuilderBookSchematicVerifier {
    override fun matches(data: BuildBookData, building: Building): Boolean {
        val expectedFile = data.schematicSha256 ?: return false
        val expectedContent = data.contentSha256 ?: return false
        return building.fileName == data.buildingId && building.schematicSha256 == expectedFile &&
            building.contentSha256 == expectedContent
    }
}

internal data class BuilderBookLifecycleHealth(
    val deliveryWaitingForSpace: Int,
    val reservationReleaseBacklog: Int,
    val registryReady: Boolean,
    val registryFailed: Boolean,
    val draftJournalReady: Boolean,
    val draftJournalFailed: Boolean,
    val recoveryBlocked: Boolean,
)

/**
 * Owns the complete durable build-book contract lifecycle.
 *
 * Selection, clipboard capture and world mutation stay in the builder runtime;
 * minting, delivery, auction handoff and anti-duplication recovery stay here so
 * their locks and persistent state cannot be cleaned up independently.
 */
internal class BuilderBookLifecycle(
    private val config: BuilderToolsConfig,
    private val messages: LocalizedMiniMessage,
    private val taskScope: LifecycleTaskScope,
    private val storageExecutor: Executor,
    private val operationLocks: BuilderOperationLocks,
    private val host: BuilderBookLifecycleHost,
    draftJournal: BuilderDraftJournal,
    draftStorage: BuilderDraftStorage,
    private val schematicVerifier: BuilderBookSchematicVerifier = PlayerBuildBookSchematicVerifier,
    private val loadBuilding: (String, String?) -> CompletableFuture<Building>,
) : AutoCloseable {
    private data class PendingMint(
        val kind: BuilderBookMintKind,
        val sourceBlueprintId: UUID,
        val sourceInstanceId: UUID?,
        val sourceInstanceGeneration: Int?,
        val blueprint: BuilderBookBlueprint,
        val outputInstanceId: UUID,
        val expiresAtMillis: Long,
    )

    private val pricing = BuilderBookPricing(config)
    private val schematicRequests = BuilderBookRequests(taskScope)
    private val quoteRequests = BuilderBookRequests(taskScope)
    val pendingSchematicRequests: Int get() = schematicRequests.size + quoteRequests.size

    fun usesInventorySource(playerId: UUID): Boolean =
        schematicRequests.contains(playerId) || quoteRequests.contains(playerId) ||
            (pendingMints[playerId]?.expiresAtMillis ?: 0L) > System.currentTimeMillis()
    private val debugLine = StructuredDebugLine("ARC_BUILDER_TOOLS")
    private val drafts = BuilderDraftLifecycle(
        config = config,
        messages = messages,
        taskScope = taskScope,
        storageExecutor = storageExecutor,
        operationLocks = operationLocks,
        host = host,
        journal = draftJournal,
        storage = draftStorage,
    )
    val recoveryIsolationReady: CompletableFuture<Unit> get() = drafts.isolationReady
    private var registry: BuilderBookRegistry? = null
    private var releaseQueue: BuilderBookReleaseQueue? = null
    private val reservationScan = BuilderBookReservationScan()
    private var mintCoordinator: BuilderBookMintCoordinator? = null
    private var statusVerifier: BuilderBookStatusVerifier? = null
    private var auctionCoordinator: BuilderBookAuctionCoordinator? = null

    /** Coordinators own native callbacks; construct them on Paper after SQL acquisition. */
    private fun bindRegistry(activeRegistry: BuilderBookRegistry) {
        releaseQueue = activeRegistry.let { activeRegistry ->
            BuilderBookReleaseQueue(
                release = activeRegistry.oneTimeUses::release,
                runSync = { action -> taskScope.runSync(action) },
                onPending = { claim, result, failure ->
                    warn(
                        "Builder-book reservation release queued for retry: instance={} operation={} type={} result={}",
                        claim.identity.useId,
                        claim.claimId,
                        BuilderToolsFailureType.of(failure),
                        result,
                    )
                },
                onRecovered = { claim ->
                    info(
                        "Builder-book reservation release recovered: instance={} operation={}",
                        claim.identity.useId,
                        claim.claimId,
                    )
                },
                onCallbackFailure = { failure ->
                    error(
                        "Builder-book reservation release callback failed: type=${BuilderToolsFailureType.of(failure)}",
                    )
                },
            )
        }
        mintCoordinator = activeRegistry.let { registry ->
            BuilderBookMintCoordinator(
                registry = registry,
                wallet = RedisEconomyBuilderBookWallet(),
                runSync = { action -> taskScope.runSync(action) },
                onManualReview = { mint ->
                    error(
                        "Builder-book mint requires manual review: " +
                            "transaction=${mint.transactionId} player=${mint.playerId} status=${mint.status} " +
                            "evidence=${mint.evidence}",
                    )
                },
            )
        }
        statusVerifier = activeRegistry.let { registry ->
            BuilderBookStatusVerifier(
                loadInstance = registry::loadInstance,
                loadBlueprint = registry::loadBlueprint,
                runSync = { action -> taskScope.runSync(action) },
            )
        }
        auctionCoordinator = activeRegistry.let { registry ->
            val serverName = ARC.serverName ?: return@let null
            BuilderBookAuctionCoordinator(
                registry = registry,
                portProvider = { HookRegistry.auctionHook },
                serverName = serverName,
                runSync = { action -> taskScope.runSync(action) },
                send = { player, path, values ->
                    send(
                        player,
                        path,
                        values.mapValues { (key, value) ->
                            if (key == "price") moneyLabel(value) else messages.literal(value)
                        },
                    )
                },
                lock = operationLocks::tryBookLock,
                unlock = operationLocks::unlockBook,
                recoveryRetryMillis = config.bookAuctionRecoveryRetry.toMillis(),
            )
        }
    }
    private val pendingMints = mutableMapOf<UUID, PendingMint>()
    private val deliveryWaitingForSpace = mutableSetOf<UUID>()
    private val deliveryRecoveries = mutableSetOf<UUID>()
    private var registryReady = !config.bookContractsEnabled
    private var registryFailed = false
    private var recoveryBlocked = false
    @Volatile private var closed = false

    fun start() {
        check(!closed) { "Builder-book lifecycle is closed" }
        checkNotNull(
            taskScope.runTimer(100L, 100L) {
                drafts.retryLockedPlayers()
                releaseQueue?.retryPending()
                if (config.bookContractsEnabled) {
                    (operationLocks.bookLockedPlayerIds() + deliveryWaitingForSpace).toList()
                        .mapNotNull(Bukkit::getPlayer)
                        .filter(Player::isOnline)
                        .forEach(::recoverDeliveries)
                    if (registryReady) {
                        Bukkit.getOnlinePlayers().forEach { player -> auctionCoordinator?.onPlayerAvailable(player) }
                    }
                }
            },
        ) { "Builder-book delivery retry task was not scheduled" }
        drafts.start()
        startContracts()
    }

    fun health(): BuilderBookLifecycleHealth {
        val draftHealth = drafts.health()
        return BuilderBookLifecycleHealth(
            deliveryWaitingForSpace = deliveryWaitingForSpace.size,
            reservationReleaseBacklog = releaseQueue?.pendingCount ?: 0,
            registryReady = registryReady,
            registryFailed = registryFailed,
            draftJournalReady = draftHealth.ready,
            draftJournalFailed = draftHealth.failed,
            recoveryBlocked = recoveryBlocked || draftHealth.recoveryBlocked,
        )
    }

    fun ensureAvailable(player: Player) {
        if (!player.hasPermission("arcbuild.book.use")) fail("errors.no-permission")
        host.ensureOperationalContext(player)
    }

    fun handleCommand(player: Player, args: List<String>) {
        when (args.firstOrNull()?.lowercase(Locale.ROOT)) {
            null, "guide", "help" -> showGuide(player)
            "status" -> showStatus(player)
            "draft" -> drafts.createDraft(player, args.drop(1))
            "activate" -> prepareActivation(player)
            "copy" -> prepareCopy(player)
            "sell" -> sell(player, args.getOrNull(1))
            "confirm" -> confirmMint(player)
            "cancel" -> cancelMint(player)
            else -> showGuide(player)
        }
    }

    /** Creates a selection-panel draft using one plain book from storage inventory in Survival. */
    fun createSelectionDraft(player: Player) {
        host.ensureOperationalContext(player)
        drafts.createDraft(player, emptyList(), fromInventory = true)
    }

    fun verifySchematic(data: BuildBookData, building: Building) {
        if (!schematicVerifier.matches(data, building)) fail("book.invalid")
    }

    private fun loadSchematic(
        player: Player,
        source: BuilderLocatedBook,
        failed: () -> Unit = {},
        ready: (Building) -> Unit,
    ) {
        quoteRequests.invalidate(player.uniqueId)
        schematicRequests.run(player, source,
            request = { loadBuilding(source.data.buildingId, source.data.schematicSha256) },
            failed = { failure ->
                if (player.isOnline) send(player, if (failure == null) "book.source-changed" else "book.invalid")
                failed()
            },
            ready = { building ->
                try {
                    host.ensureOperationalContext(player)
                    verifySchematic(source.data, building)
                    ready(building)
                } catch (failure: BuilderUserFailure) {
                    send(player, failure.path, failure.values)
                    failed()
                } catch (failure: Throwable) {
                    error("Builder-book schematic continuation failed", failure)
                    send(player, "book.failed")
                    failed()
                }
            },
        )
    }

    fun preparePreviewActivation(
        player: Player,
        source: BuilderLocatedBook,
        complete: (BuilderBookBlueprint?) -> Unit,
    ) {
        prepareActivation(player, source, announce = false, complete)
    }

    fun currentPreviewActivation(player: Player, expected: BuildBookData): BuilderBookBlueprint? {
        val now = System.currentTimeMillis()
        val pending = pendingMints[player.uniqueId]?.takeIf {
            it.kind == BuilderBookMintKind.CREATE && it.expiresAtMillis > now
        } ?: return null
        if (!matchesPendingSource(expected, pending)) return null
        if (matchingInventorySources(player, pending).size != 1) return null
        return pending.blueprint
    }

    fun confirmPreviewActivation(player: Player, expected: BuildBookData, complete: (Boolean) -> Unit) {
        try {
            val pending = pendingMints[player.uniqueId] ?: fail("book.quote-expired")
            if (!matchesPendingSource(expected, pending)) fail("book.source-changed")
            confirmMint(player, completed = complete)
        } catch (failure: BuilderUserFailure) {
            send(player, failure.path, failure.values)
            complete(false)
        } catch (failure: Throwable) {
            error("Builder-book preview activation failed for ${player.name}", failure)
            send(player, "book.failed")
            complete(false)
        }
    }

    fun invalidateSchematicRequests(playerId: UUID): Boolean {
        val loading = schematicRequests.invalidate(playerId)
        val quoting = quoteRequests.invalidate(playerId)
        val preparing = drafts.cancelPreparation(playerId)
        return loading || quoting || preparing
    }

    fun cancelPreviewActivation(playerId: UUID) {
        invalidateSchematicRequests(playerId)
        if (pendingMints[playerId]?.kind == BuilderBookMintKind.CREATE) pendingMints.remove(playerId)
    }

    fun reserveForBuild(player: Player, plan: BuilderPlan, plannedMode: GameMode) {
        val activeRegistry = requireRegistry()
        val serverName = ARC.serverName ?: run {
            operationLocks.unlock(plan)
            fail("book.registry-unavailable")
        }
        operationLocks.lockBook(player.uniqueId)
        reservationScan.noteLive(plan.id)
        activeRegistry.oneTimeUses.claim(BuilderBookOneTimeUse.request(plan, serverName)).whenComplete { result, failure ->
            taskScope.runSync {
                if (failure != null || result == null) {
                    releasePlanReservation(plan)
                    operationLocks.unlockBook(player.uniqueId)
                    operationLocks.unlock(plan)
                    send(player, "book.registry-unavailable")
                    return@runSync
                }
                if (result !is OneTimeUseClaimResult.Acquired) {
                    operationLocks.unlockBook(player.uniqueId)
                    operationLocks.unlock(plan)
                    send(player, if (result == OneTimeUseClaimResult.IdentityConflict) "book.stale" else "book.duplicate")
                    return@runSync
                }
                if (!player.isOnline || player.isDead || player.gameMode != plannedMode ||
                    plan.expiresAtMillis <= System.currentTimeMillis()
                ) {
                    releasePlanReservation(plan)
                    operationLocks.unlockBook(player.uniqueId)
                    operationLocks.unlock(plan)
                    if (player.isOnline && !player.isDead) {
                        send(player, if (player.gameMode != plannedMode) "errors.game-mode-changed" else "errors.expired")
                    }
                    return@runSync
                }
                operationLocks.unlockBook(player.uniqueId)
                host.startJournaledOperation(player, plan, plannedMode)
            }
        }
    }

    fun releasePlanReservation(plan: BuilderPlan) {
        if (plan.bookInstanceId == null) return
        val queue = releaseQueue ?: run {
            recoveryBlocked = true
            return
        }
        val serverName = ARC.serverName ?: run {
            recoveryBlocked = true
            return
        }
        queue.request(BuilderBookOneTimeUse.claim(plan, serverName))
    }

    /** The durable CANCELLED record is also the retry evidence if SQL is unavailable before shutdown. */
    fun settleCancelledConstruction(project: BuilderConstructionProjectRecord) {
        val instanceId = project.plan.bookInstanceId ?: return
        val activeRegistry = registry ?: return
        val serverName = ARC.serverName ?: return
        if (closed || !registryReady || project.state != BuilderConstructionProjectState.CANCELLED) return
        reservationScan.noteLive(project.projectId)
        activeRegistry.loadInstance(instanceId).whenComplete { instance, failure ->
            taskScope.runSync {
                if (closed || ARC.serverName != serverName) return@runSync
                if (failure != null || instance == null) {
                    warn(
                        "Builder-book cancellation needs reservation verification: operation={} type={}",
                        project.projectId, BuilderToolsFailureType.of(failure),
                    )
                    return@runSync
                }
                settleConstructionReservation(serverName, instance, project, host.localJournalRecord(project.projectId)?.plan)
            }
        }
    }

    private fun settleConstructionReservation(
        serverName: String,
        instance: BuilderBookInstance,
        project: BuilderConstructionProjectRecord?,
        legacyPlan: BuilderPlan?,
    ): Boolean {
        when (BuilderConstructionReservation.resolve(serverName, instance, project, legacyPlan)) {
            BuilderConstructionReservation.OTHER_OPERATION -> return false
            BuilderConstructionReservation.HOLD -> if (project?.state == BuilderConstructionProjectState.CANCELLED) {
                warn("Builder-book cancellation retained an unverified reservation: operation={}", project.projectId)
            }
            BuilderConstructionReservation.RELEASE -> releasePlanReservation(checkNotNull(project).plan)
            BuilderConstructionReservation.CONSUME -> {
                val plan = checkNotNull(project).plan
                commitPlanReservation(plan) { consumed, failure ->
                    if (!consumed) {
                        warn(
                            "Builder-book cancellation requires consumption recovery: operation={} type={}",
                            plan.id, BuilderToolsFailureType.of(failure),
                        )
                    }
                }
            }
        }
        return true
    }

    fun commitPlanReservation(plan: BuilderPlan, complete: (Boolean, Throwable?) -> Unit) {
        val activeRegistry = registry
        val serverName = ARC.serverName
        if (activeRegistry == null || serverName == null) {
            complete(false, IllegalStateException("Builder-book registry identity is unavailable"))
            return
        }
        activeRegistry.oneTimeUses.commit(BuilderBookOneTimeUse.claim(plan, serverName)).whenComplete { consumed, failure ->
            taskScope.runSync {
                val accepted = failure == null &&
                    (consumed == OneTimeUseCommitResult.COMMITTED || consumed == OneTimeUseCommitResult.ALREADY_COMMITTED)
                complete(
                    accepted,
                    failure ?: if (accepted) null else IllegalStateException("Builder-book reservation commit was rejected: $consumed"),
                )
            }
        }
    }

    fun onPlayerAvailable(player: Player) {
        if (operationLocks.isRecoveryLocked(player.uniqueId)) return
        drafts.onPlayerAvailable(player)
        recoverDeliveries(player)
        if (registryReady) auctionCoordinator?.onPlayerAvailable(player)
    }

    fun onPlayerQuit(playerId: UUID) {
        schematicRequests.invalidate(playerId)
        quoteRequests.invalidate(playerId)
        pendingMints.remove(playerId)
        drafts.onPlayerQuit(playerId)
    }

    fun onGeneralRecoveryFinished() {
        reconcileReservations()
    }

    fun rejectUnsafeAuctionSale(player: Player) {
        send(player, "book.auction-use-safe-command")
    }

    private fun showGuide(player: Player) {
        messages.renderLines("book.guide", locale(player)).forEach(player::sendMessage)
        showStatus(player)
    }

    private fun showStatus(player: Player) {
        if (drafts.hasPending(player.uniqueId)) {
            drafts.showPendingStatus(player)
            return
        }
        val now = System.currentTimeMillis()
        val playerId = player.uniqueId
        val quote = pendingMints[playerId]?.takeIf { it.expiresAtMillis > now }
        if (quote == null) pendingMints.remove(playerId)
        val held = BuildBookCodec.read(player.inventory.itemInMainHand)
        val heldAuctionToken = BuilderBookAuctionTokenCodec.read(player.inventory.itemInMainHand)
        val presentedIdentity = BuilderBookPresentedIdentity.from(held)
        if (BuilderBookStatusLookupPolicy.shouldVerify(quote != null, presentedIdentity, heldAuctionToken != null)) {
            val expectedIdentity = checkNotNull(presentedIdentity)
            if (!registryReady) {
                send(player, if (registryFailed) "book.registry-unavailable" else "book.registry-starting")
                return
            }
            val verifier = statusVerifier
            if (verifier == null) {
                send(player, "book.registry-unavailable")
                return
            }
            val start = verifier.verify(
                playerId = playerId,
                expected = expectedIdentity,
                currentIdentity = {
                    val current = player.inventory.itemInMainHand
                    if (BuilderBookAuctionTokenCodec.read(current) != null) null
                    else BuilderBookPresentedIdentity.from(BuildBookCodec.read(current))
                },
                complete = status@{ verification ->
                    if (!player.isOnline) return@status
                    if (pendingMints[playerId]?.expiresAtMillis?.let { it > System.currentTimeMillis() } == true) {
                        showStatus(player)
                        return@status
                    }
                    when (verification) {
                        is BuilderBookStatusVerification.Active -> send(
                            player,
                            "book.status.active",
                            mapOf(
                                "name" to displayTitle(verification.blueprint.title),
                                "price" to moneyLabel(formatMinor(verification.blueprint.issuePriceMinor)),
                            ),
                        )
                        BuilderBookStatusVerification.Stale -> send(player, "book.stale")
                        BuilderBookStatusVerification.SourceChanged -> send(player, "book.status.changed")
                        BuilderBookStatusVerification.RegistryUnavailable -> send(player, "book.registry-unavailable")
                    }
                },
            )
            when (start) {
                BuilderBookStatusLookupStart.STARTED -> send(player, "book.status.checking")
                BuilderBookStatusLookupStart.ALREADY_PENDING -> Unit
                BuilderBookStatusLookupStart.CLOSED -> send(player, "book.registry-unavailable")
            }
            return
        }
        val previewOpen = held?.takeIf { it.draft }?.let { BuildingManager.hasExactOpenPreview(player, it) } == true
        val clipboard = host.currentClipboard(playerId)
        val selection = host.currentSelection(player)
        val selectionPoints = host.currentSelectionPoints(player)
        val stage = BuilderBookJourney.resolve(
            BuilderBookJourneySnapshot(
                hasQuote = quote != null,
                deliveryPending = held?.deliveryPending == true,
                auctionLocked = heldAuctionToken != null,
                draft = held?.draft == true,
                previewOpen = previewOpen,
                active = held?.available == true,
                hasClipboard = clipboard != null,
                hasSelection = selection != null,
                hasFirstPoint = selectionPoints.first != null,
                hasSecondPoint = selectionPoints.second != null,
            ),
        )
        when (stage) {
            BuilderBookJourneyStage.QUOTE -> send(
                player,
                stage.messagePath,
                mapOf(
                    "price" to moneyLabel(formatMinor(checkNotNull(quote).blueprint.issuePriceMinor)),
                    "seconds" to messages.literal(((quote.expiresAtMillis - now) / 1_000L).coerceAtLeast(1L)),
                ),
            )
            BuilderBookJourneyStage.DELIVERY,
            BuilderBookJourneyStage.AUCTION_LOCKED,
            BuilderBookJourneyStage.START,
            -> send(player, stage.messagePath)
            BuilderBookJourneyStage.FIRST_POINT,
            BuilderBookJourneyStage.SECOND_POINT,
            -> {
                val point = checkNotNull(
                    if (stage == BuilderBookJourneyStage.FIRST_POINT) selectionPoints.first else selectionPoints.second,
                )
                send(
                    player,
                    stage.messagePath,
                    mapOf(
                        "x" to messages.literal(point.x),
                        "y" to messages.literal(point.y),
                        "z" to messages.literal(point.z),
                    ),
                )
            }
            BuilderBookJourneyStage.PREVIEW,
            BuilderBookJourneyStage.DRAFT,
            -> send(player, stage.messagePath, mapOf("name" to displayTitle(checkNotNull(held).title)))
            BuilderBookJourneyStage.ACTIVE -> send(
                player,
                stage.messagePath,
                mapOf(
                    "name" to displayTitle(checkNotNull(held).title),
                    "price" to moneyLabel(formatMinor(checkNotNull(held.issuePriceMinor))),
                ),
            )
            BuilderBookJourneyStage.CLIPBOARD -> send(
                player,
                stage.messagePath,
                mapOf("count" to messages.literal(checkNotNull(clipboard).blocks.size)),
            )
            BuilderBookJourneyStage.SELECTION -> send(
                player,
                stage.messagePath,
                mapOf(
                    "x" to messages.literal(checkNotNull(selection).sizeX),
                    "y" to messages.literal(selection.sizeY),
                    "z" to messages.literal(selection.sizeZ),
                    "volume" to messages.literal(selection.volume),
                ),
            )
        }
    }

    private fun prepareActivation(player: Player) {
        val held = player.inventory.itemInMainHand
        val data = BuildBookCodec.read(held)?.takeIf { it.draft } ?: fail("book.draft-required")
        prepareActivation(
            player = player,
            source = BuilderLocatedBook(player.inventory.heldItemSlot, held, data),
            announce = true,
            complete = {},
        )
    }

    private fun prepareActivation(
        player: Player,
        source: BuilderLocatedBook,
        announce: Boolean,
        complete: (BuilderBookBlueprint?) -> Unit,
        loaded: Building? = null,
    ) {
        if (!player.hasPermission("arcbuild.book.create")) fail("errors.no-permission")
        val activeRegistry = requireRegistry()
        val data = source.data.takeIf { it.draft } ?: fail("book.draft-required")
        if (source.item.amount != 1) fail("book.duplicate")
        if (data.creatorId != player.uniqueId) fail("book.creator-only")
        requireExactDraftPreview(player, data)
        if (loaded == null) {
            loadSchematic(player, source, failed = { complete(null) }) {
                prepareActivation(player, source, announce, complete, it)
            }
            return
        }
        verifySchematic(data, loaded)
        val blueprintId = checkNotNull(data.blueprintId)
        quoteRequests.run(player, source,
            request = { activeRegistry.loadBlueprint(blueprintId).thenApply { it to Unit } },
            failed = { failure ->
                if (player.isOnline) send(player, if (failure == null) "book.source-changed" else "book.registry-unavailable")
                complete(null)
            },
            ready = { result ->
                val existing = result.first
                try {
                    requireExactDraftPreview(player, data)
                    if (inventoryBooks(player).count { (_, item, candidate) -> item.amount == 1 && candidate == data } != 1) {
                        fail("book.source-changed")
                    }
                    val blueprint = if (existing != null) {
                        if (!matchesBlueprint(data, existing)) fail("book.invalid")
                        existing
                    } else {
                        when (val quoted = pricing.quote(player, loaded)) {
                            is BuilderBookQuoteResult.Ready -> BuilderBookBlueprint(
                                blueprintId = blueprintId,
                                creatorId = checkNotNull(data.creatorId),
                                creatorName = data.creatorName ?: player.name,
                                title = data.title,
                                buildingId = data.buildingId,
                                contentSha256 = checkNotNull(data.contentSha256),
                                schematicSha256 = checkNotNull(data.schematicSha256),
                                sourceRotation = data.sourceRotation,
                                blockCount = data.blockCount ?: quoted.quote.materialItems,
                                materialTypes = quoted.quote.materialTypes,
                                materialItems = quoted.quote.materialItems,
                                materialCostMinor = quoted.quote.cost.materialCostMinor,
                                constructionFeeMinor = quoted.quote.cost.constructionFeeMinor,
                                issuePriceMinor = quoted.quote.cost.issuePriceMinor,
                                createdAtMillis = System.currentTimeMillis(),
                                playerMaterials = quoted.quote.playerMaterials,
                            ).validated()
                            BuilderBookQuoteResult.ShopUnavailable -> fail("book.shop-unavailable")
                            BuilderBookQuoteResult.LimitExceeded -> fail("book.price-limit")
                        }
                    }
                    pendingMints[player.uniqueId] = PendingMint(
                        kind = BuilderBookMintKind.CREATE,
                        sourceBlueprintId = blueprintId,
                        sourceInstanceId = null,
                        sourceInstanceGeneration = null,
                        blueprint = blueprint,
                        outputInstanceId = UUID.randomUUID(),
                        expiresAtMillis = System.currentTimeMillis() + config.planTtl.toMillis(),
                    )
                    if (announce) sendMintQuote(player, blueprint, "activation")
                    complete(blueprint)
                } catch (userFailure: BuilderUserFailure) {
                    send(player, userFailure.path, userFailure.values)
                    complete(null)
                } catch (unexpected: Throwable) {
                    error("Builder-book activation quote failed for ${player.name}", unexpected)
                    send(player, "book.failed")
                    complete(null)
                }
            },
        )
    }

    private fun prepareCopy(player: Player, loaded: Building? = null) {
        if (!player.hasPermission("arcbuild.book.create")) fail("errors.no-permission")
        val activeRegistry = requireRegistry()
        val held = player.inventory.itemInMainHand
        val data = BuildBookCodec.read(held)?.takeIf { it.available } ?: fail("book.active-required")
        if (!BuilderBookCopyPolicy.canRequest(player.uniqueId, data)) fail("book.creator-only")
        if (held.amount != 1) fail("book.duplicate")
        if (BuilderBookAuctionTokenCodec.read(held) != null) fail("book.auction-locked")
        if (player.inventory.firstEmpty() == -1) fail("book.inventory-full")
        if (loaded == null) {
            loadSchematic(player, BuilderLocatedBook(player.inventory.heldItemSlot, held, data)) { prepareCopy(player, it) }
            return
        }
        verifySchematic(data, loaded)
        val instanceId = checkNotNull(data.instanceId)
        quoteRequests.run(player, BuilderLocatedBook(player.inventory.heldItemSlot, held, data),
            request = {
                activeRegistry.loadInstance(instanceId).thenCompose { instance ->
                    if (instance == null) CompletableFuture.completedFuture(null to null)
                    else activeRegistry.loadBlueprint(instance.blueprintId).thenApply { blueprint -> instance to blueprint }
                }
            },
            failed = { failure ->
                if (player.isOnline) send(player, if (failure == null) "book.source-changed" else "book.registry-unavailable")
            },
            ready = ready@{ (instance, blueprint) ->
                if (instance == null) { send(player, "book.duplicate"); return@ready }
                if (instance.status != BuilderBookInstanceStatus.AVAILABLE || instance.blueprintId != data.blueprintId ||
                    instance.ownerId != player.uniqueId || instance.generation != data.instanceGeneration) {
                    send(player, "book.stale")
                    return@ready
                }
                if (blueprint == null) { send(player, "book.invalid"); return@ready }
                if (!BuilderBookCopyPolicy.canConfirm(player.uniqueId, data.creatorId, blueprint.creatorId)) {
                    send(player, "book.creator-only")
                    return@ready
                }
                if (!matchesBlueprint(data, blueprint)) { send(player, "book.invalid"); return@ready }
                pendingMints[player.uniqueId] = PendingMint(
                    kind = BuilderBookMintKind.COPY,
                    sourceBlueprintId = blueprint.blueprintId,
                    sourceInstanceId = instanceId,
                    sourceInstanceGeneration = data.instanceGeneration,
                    blueprint = blueprint,
                    outputInstanceId = UUID.randomUUID(),
                    expiresAtMillis = System.currentTimeMillis() + config.planTtl.toMillis(),
                )
                sendMintQuote(player, blueprint, "copy")
            },
        )
    }

    private fun sell(player: Player, rawPrice: String?, loaded: Building? = null) {
        if (!player.hasPermission("arcbuild.book.sell")) fail("errors.no-permission")
        requireRegistry()
        if (operationLocks.isPlayerLocked(player.uniqueId)) fail("errors.busy")
        val price = BuilderBookAuctionPrice.parse(rawPrice) ?: fail("book.auction-price")
        val held = player.inventory.itemInMainHand
        val data = BuildBookCodec.read(held)?.takeIf { it.available } ?: fail("book.active-required")
        if (held.amount != 1) fail("book.duplicate")
        if (BuilderBookAuctionTokenCodec.read(held) != null) fail("book.auction-locked")
        if (loaded == null) {
            loadSchematic(player, BuilderLocatedBook(player.inventory.heldItemSlot, held, data)) { sell(player, rawPrice, it) }
            return
        }
        verifySchematic(data, loaded)
        val coordinator = auctionCoordinator ?: fail("book.auction-unavailable")
        coordinator.sell(player, data, held.clone(), price)
    }

    private fun confirmMint(player: Player, loaded: Building? = null, completed: (Boolean) -> Unit = {}) {
        val activeRegistry = requireRegistry()
        val coordinator = mintCoordinator ?: fail("book.registry-unavailable")
        if (operationLocks.isPlayerLocked(player.uniqueId)) fail("errors.busy")
        val pending = pendingMints[player.uniqueId] ?: fail("book.quote-expired")
        if (pending.expiresAtMillis <= System.currentTimeMillis()) {
            pendingMints.remove(player.uniqueId)
            fail("book.quote-expired")
        }
        val sources = matchingInventorySources(player, pending)
        if (sources.size != 1) fail("book.source-changed")
        val (sourceSlot, held, data) = sources.single()
        if (
            pending.kind == BuilderBookMintKind.COPY &&
            !BuilderBookCopyPolicy.canConfirm(player.uniqueId, data.creatorId, pending.blueprint.creatorId)
        ) {
            pendingMints.remove(player.uniqueId)
            fail("book.creator-only")
        }
        if (!matchesPendingSource(data, pending) || held.amount != 1) fail("book.source-changed")
        if (pending.kind == BuilderBookMintKind.CREATE) requireExactDraftPreview(player, data)
        if (pending.kind == BuilderBookMintKind.COPY && player.inventory.firstEmpty() == -1) fail("book.inventory-full")
        if (loaded == null) {
            loadSchematic(player, BuilderLocatedBook(sourceSlot, held, data), failed = { completed(false) }) {
                confirmMint(player, it, completed)
            }
            return
        }
        verifySchematic(data, loaded)
        pendingMints.remove(player.uniqueId)
        operationLocks.lockBook(player.uniqueId)
        val transactionId = UUID.randomUUID()
        val transform = data.transform.validated()
        val intent = BuilderBookMint(
            transactionId = transactionId,
            kind = pending.kind,
            playerId = player.uniqueId,
            blueprint = pending.blueprint,
            instanceId = pending.outputInstanceId,
            sourceInstanceId = pending.sourceInstanceId,
            sourceInstanceGeneration = pending.sourceInstanceGeneration,
            placement = BuilderBookPlacement(transform.rotation, transform.offsetX, transform.offsetY, transform.offsetZ),
            createdAtMillis = System.currentTimeMillis(),
        ).validated()
        val sourceId = pending.sourceInstanceId
        if (sourceId == null) {
            startMint(player, intent, coordinator)
            completed(true)
            return
        }
        val serverName = ARC.serverName ?: run {
            operationLocks.unlockBook(player.uniqueId)
            fail("book.registry-unavailable")
        }
        val sourceClaimRequest = BuilderBookOneTimeUse.request(
            instanceId = sourceId,
            expectedGeneration = checkNotNull(pending.sourceInstanceGeneration),
            blueprintId = pending.blueprint.blueprintId,
            buildingId = pending.blueprint.buildingId,
            schematicSha256 = pending.blueprint.schematicSha256,
            operationId = transactionId,
            playerId = player.uniqueId,
            serverName = serverName,
        )
        completed(true)
        reservationScan.noteLive(transactionId)
        activeRegistry.oneTimeUses.claim(sourceClaimRequest).whenComplete { reservation, failure ->
            taskScope.runSync {
                if (failure != null || reservation == null) {
                    releaseSource(OneTimeUseClaim.acquired(sourceClaimRequest, newlyCreated = false))
                    operationLocks.unlockBook(player.uniqueId)
                    send(player, "book.registry-unavailable")
                } else if (reservation is OneTimeUseClaimResult.Acquired) {
                    startMint(player, intent, coordinator)
                } else {
                    operationLocks.unlockBook(player.uniqueId)
                    send(player, if (reservation == OneTimeUseClaimResult.IdentityConflict) "book.stale" else "book.duplicate")
                }
            }
        }
    }

    private fun startMint(player: Player, intent: BuilderBookMint, coordinator: BuilderBookMintCoordinator) {
        coordinator.mint(intent) { result ->
            when (result) {
                is BuilderBookMintResult.Issued -> deliverIssuedBook(player, result.mint)
                BuilderBookMintResult.Busy -> finishFailedMint(player, intent, "errors.busy", releaseSource = true)
                BuilderBookMintResult.EconomyUnavailable -> finishFailedMint(player, intent, "book.economy-unavailable", releaseSource = true)
                BuilderBookMintResult.InsufficientFunds -> finishFailedMint(player, intent, "book.insufficient-funds", releaseSource = true)
                BuilderBookMintResult.PaymentRejected -> finishFailedMint(player, intent, "book.payment-failed", releaseSource = true)
                BuilderBookMintResult.RegistryUnavailable -> finishFailedMint(player, intent, "book.registry-unavailable", releaseSource = true)
                BuilderBookMintResult.Refunded -> finishFailedMint(player, intent, "book.refunded", releaseSource = true)
                BuilderBookMintResult.ManualReview -> finishFailedMint(player, intent, "book.manual-review", releaseSource = false)
            }
        }
    }

    private fun deliverIssuedBook(player: Player, mint: BuilderBookMint) {
        if (!player.isOnline) return
        val data = registeredBookData(
            mint.blueprint,
            mint.instanceId,
            BuilderBookInstance.INITIAL_GENERATION,
            mint.placement,
        )
        val existing = inventoryBooksWithInstance(player, mint.instanceId)
        if (existing.size > 1 || (existing.size == 1 && existing.single().second != data)) {
            error("Builder-book issued item conflicts with local inventory: transaction=${mint.transactionId} instance=${mint.instanceId}")
            send(player, "book.manual-review")
            return
        }
        if (existing.isEmpty()) {
            val draft = if (mint.kind == BuilderBookMintKind.CREATE) {
                inventoryBooks(player).singleOrNull { (_, item, candidate) ->
                    item.amount == 1 && candidate.draft && candidate.blueprintId == mint.blueprint.blueprintId
                }
            } else {
                null
            }
            if (draft != null) {
                replaceOneBook(player, draft.first, draft.second, BuildBookItems.create(data))
            } else {
                if (player.inventory.firstEmpty() == -1) {
                    waitForDeliverySpace(player)
                    return
                }
                check(player.inventory.addItem(BuildBookItems.create(data)).isEmpty()) {
                    "Paid builder book did not fit after preflight"
                }
            }
            player.updateInventory()
        }
        markDelivered(player, mint.instanceId, mint.transactionId, sourceBookClaim(mint), recovered = false)
    }

    private fun markDelivered(
        player: Player,
        instanceId: UUID,
        transactionId: UUID,
        sourceClaim: OneTimeUseClaim?,
        recovered: Boolean,
        finished: () -> Unit = {},
    ) {
        val activeRegistry = registry ?: return finished()
        activeRegistry.markDelivered(instanceId, transactionId, System.currentTimeMillis()).whenComplete { delivered, failure ->
            taskScope.runSync {
                if (failure != null || delivered != true) {
                    error(
                        "Builder-book delivery requires retry: transaction=$transactionId instance=$instanceId " +
                            "type=${BuilderToolsFailureType.of(failure)} result=$delivered",
                    )
                    if (player.isOnline) send(player, "book.delivery-pending")
                    finished()
                    return@runSync
                }
                if (!completeLocalDelivery(player, instanceId)) {
                    error("Builder-book delivery item disappeared while locked: transaction=$transactionId instance=$instanceId")
                    if (player.isOnline) send(player, "book.manual-review")
                    deliveryRecoveries += player.uniqueId
                    releaseSource(sourceClaim)
                    return@runSync
                }
                val previewRefreshed = sourceClaim == null && runCatching {
                    inventoryBooksWithInstance(player, instanceId).singleOrNull()?.second?.let { deliveredBook ->
                        BuildingManager.updatePendingTransform(player, deliveredBook) ==
                            PreviewTransformUpdateResult.UPDATED
                    } == true
                }.getOrElse { failure ->
                    warn(
                        "Builder-book paid delivery completed but preview refresh failed for {}: type={}",
                        player.name,
                        BuilderToolsFailureType.of(failure),
                    )
                    false
                }
                releaseSource(sourceClaim) {
                    operationLocks.unlockBook(player.uniqueId)
                    deliveryWaitingForSpace -= player.uniqueId
                    if (player.isOnline) {
                        send(
                            player,
                            when {
                                recovered -> "book.delivery-recovered"
                                sourceClaim != null -> "book.copied"
                                previewRefreshed -> "book.activated-preview"
                                else -> "book.activated"
                            },
                        )
                    }
                    finished()
                }
            }
        }
    }

    private fun finishFailedMint(
        player: Player,
        mint: BuilderBookMint,
        messagePath: String,
        releaseSource: Boolean,
    ) {
        val finish = {
            operationLocks.unlockBook(player.uniqueId)
            deliveryWaitingForSpace -= player.uniqueId
            if (player.isOnline) send(player, messagePath)
        }
        if (releaseSource) releaseSource(sourceBookClaim(mint), finish) else finish()
    }

    private fun releaseSource(claim: OneTimeUseClaim?, done: () -> Unit = {}) {
        if (claim == null) return done()
        val queue = releaseQueue ?: run {
            recoveryBlocked = true
            return done()
        }
        queue.request(claim, done)
    }

    private fun sourceBookClaim(mint: BuilderBookMint): OneTimeUseClaim? {
        val sourceId = mint.sourceInstanceId ?: return null
        val serverName = ARC.serverName ?: run {
            recoveryBlocked = true
            error("Builder-book copy source recovery has no backend identity: transaction=${mint.transactionId}")
            return null
        }
        return OneTimeUseClaim.acquired(
            BuilderBookOneTimeUse.request(
                instanceId = sourceId,
                expectedGeneration = checkNotNull(mint.sourceInstanceGeneration),
                blueprintId = mint.blueprint.blueprintId,
                buildingId = mint.blueprint.buildingId,
                schematicSha256 = mint.blueprint.schematicSha256,
                operationId = mint.transactionId,
                playerId = mint.playerId,
                serverName = serverName,
            ),
            newlyCreated = false,
        )
    }

    fun cancelMint(player: Player, previewLoading: Boolean = false) {
        val loading = invalidateSchematicRequests(player.uniqueId)
        if (pendingMints.remove(player.uniqueId) != null) send(player, "book.quote-cancelled")
        else if (BuildingManager.closePreview(player.uniqueId)) send(player, "book.preview-cancelled")
        else if (loading || previewLoading) send(player, "book.quote-cancelled")
        else fail("book.nothing-to-cancel")
    }

    private fun waitForDeliverySpace(player: Player) {
        operationLocks.unlockBook(player.uniqueId)
        if (deliveryWaitingForSpace.add(player.uniqueId)) send(player, "book.delivery-space")
    }

    private fun sendMintQuote(player: Player, blueprint: BuilderBookBlueprint, kind: String) {
        send(
            player,
            "book.quote",
            mapOf(
                "kind" to messages.render("book.quote-kind.$kind", locale(player)),
                "name" to displayTitle(blueprint.title),
                "blocks" to messages.literal(blueprint.blockCount),
                "items" to messages.literal(blueprint.materialItems),
                "types" to messages.literal(blueprint.materialTypes),
                "materials" to moneyLabel(formatMinor(blueprint.materialCostMinor)),
                "labor" to moneyLabel(formatMinor(blueprint.constructionFeeMinor)),
                "price" to moneyLabel(formatMinor(blueprint.issuePriceMinor)),
                "required" to playerMaterialsSummary(player, blueprint.playerMaterials),
                "seconds" to messages.literal(config.planTtl.seconds),
            ),
        )
    }

    private fun matchesPendingSource(data: BuildBookData, pending: PendingMint): Boolean =
        data.blueprintId == pending.sourceBlueprintId &&
            data.instanceId == pending.sourceInstanceId &&
            data.instanceGeneration == pending.sourceInstanceGeneration &&
            ((pending.kind == BuilderBookMintKind.CREATE && data.draft) ||
                (pending.kind == BuilderBookMintKind.COPY && data.available)) &&
            matchesBlueprint(data, pending.blueprint)

    private fun matchingInventorySources(
        player: Player,
        pending: PendingMint,
    ): List<Triple<Int, ItemStack, BuildBookData>> = inventoryBooks(player).filter { (_, item, data) ->
        item.amount == 1 && matchesPendingSource(data, pending)
    }

    private fun inventoryBooks(player: Player): List<Triple<Int, ItemStack, BuildBookData>> =
        (0 until player.inventory.size).mapNotNull { slot ->
            val item = player.inventory.getItem(slot) ?: return@mapNotNull null
            val data = BuildBookCodec.read(item) ?: return@mapNotNull null
            Triple(slot, item, data)
        }

    private fun requireExactDraftPreview(player: Player, data: BuildBookData) {
        if (!BuildingManager.hasExactOpenPreview(player, data)) fail("book.preview-required")
    }

    private fun matchesBlueprint(data: BuildBookData, blueprint: BuilderBookBlueprint): Boolean =
        data.blueprintId == blueprint.blueprintId &&
            data.creatorId == blueprint.creatorId &&
            data.creatorName == blueprint.creatorName &&
            data.title == blueprint.title &&
            data.buildingId == blueprint.buildingId &&
            data.contentSha256 == blueprint.contentSha256 &&
            data.schematicSha256 == blueprint.schematicSha256 &&
            data.sourceRotation == blueprint.sourceRotation &&
            data.blockCount == blueprint.blockCount &&
            (data.draft || data.playerMaterials == blueprint.playerMaterials) &&
            (data.issuePriceMinor == null || data.issuePriceMinor == blueprint.issuePriceMinor)

    private fun registeredBookData(
        blueprint: BuilderBookBlueprint,
        instanceId: UUID,
        instanceGeneration: Int,
        placement: BuilderBookPlacement,
        deliveryPending: Boolean = true,
    ): BuildBookData = BuildBookData(
        buildingId = blueprint.buildingId,
        title = blueprint.title,
        transform = BuildBookTransform(placement.rotation, placement.offsetX, placement.offsetY, placement.offsetZ),
        sourceRotation = blueprint.sourceRotation,
        playerCreated = true,
        creatorId = blueprint.creatorId,
        creatorName = blueprint.creatorName,
        blueprintId = blueprint.blueprintId,
        instanceId = instanceId,
        instanceGeneration = instanceGeneration,
        issuePriceMinor = blueprint.issuePriceMinor,
        contentSha256 = blueprint.contentSha256,
        schematicSha256 = blueprint.schematicSha256,
        deliveryPending = deliveryPending,
        blockCount = blueprint.blockCount,
        cooldownSeconds = 0,
        playerMaterials = blueprint.playerMaterials,
    ).validated()

    private fun inventoryBooksWithInstance(player: Player, instanceId: UUID): List<Pair<Int, BuildBookData>> =
        (0 until player.inventory.size).mapNotNull { slot ->
            val data = player.inventory.getItem(slot)?.let(BuildBookCodec::read) ?: return@mapNotNull null
            if (data.instanceId == instanceId) slot to data else null
        }

    private fun completeLocalDelivery(player: Player, instanceId: UUID): Boolean {
        val matches = inventoryBooksWithInstance(player, instanceId)
        if (matches.size != 1) return false
        val (slot, data) = matches.single()
        if (!data.deliveryPending) return true
        val item = player.inventory.getItem(slot) ?: return false
        player.inventory.setItem(slot, BuildBookCodec.update(item, data.copy(deliveryPending = false).validated()))
        player.updateInventory()
        return true
    }

    private fun localPendingBookInstances(player: Player): List<UUID> = player.inventory.contents
        .filterNotNull()
        .mapNotNull { BuildBookCodec.read(it)?.takeIf(BuildBookData::deliveryPending)?.instanceId }

    private fun requireRegistry(): BuilderBookRegistry {
        if (!config.bookContractsEnabled) fail("book.contracts-disabled")
        if (registryFailed) fail("book.registry-unavailable")
        if (!registryReady) fail("book.registry-starting")
        return registry ?: fail("book.registry-unavailable")
    }

    private fun startContracts() {
        if (!config.bookContractsEnabled) return
        try {
            val sql = SqlRuntime.create(config.bookSqlConfig().connection(), "arc-builder-books")
            val active = try {
                BuilderBookSqlRegistry(sql)
            } catch (failure: Throwable) {
                runCatching(sql::close).exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
            registry = active
            bindRegistry(active)
            initializeContracts()
        } catch (failure: Throwable) {
            registryFailed = true
            error("Builder-book MySQL runtime could not be initialized: type=${BuilderToolsFailureType.of(failure)}")
        }
    }

    private fun initializeContracts() {
        val activeRegistry = registry ?: return
        activeRegistry.initialize().whenComplete { _, failure ->
            taskScope.runSync {
                if (closed) return@runSync
                if (failure != null) {
                    registryFailed = true
                    error("Builder-book MySQL initialization failed: type=${BuilderToolsFailureType.of(failure)}")
                    return@runSync
                }
                registryReady = true
                registryFailed = false
                info(debugLine.line("event" to "book_registry_ready"))
                auctionCoordinator?.start()
                recoverOpenMints()
                Bukkit.getOnlinePlayers().forEach(::recoverDeliveries)
                reconcileReservations()
            }
        }
    }

    private fun recoverOpenMints() {
        val activeRegistry = registry ?: return
        val coordinator = mintCoordinator ?: return
        activeRegistry.openMints().whenComplete { mints, failure ->
            taskScope.runSync {
                if (closed) return@runSync
                if (failure != null || mints == null) {
                    registryFailed = true
                    registryReady = false
                    error(
                        "Builder-book mint recovery scan failed: " +
                            "type=${BuilderToolsFailureType.of(failure)} result_present=${mints != null}",
                    )
                    return@runSync
                }
                recoverMintsWithNames(coordinator, mints)
            }
        }
    }

    private fun recoverMintsWithNames(coordinator: BuilderBookMintCoordinator, mints: List<BuilderBookMint>) {
        val refundCandidates = setOf(
            BuilderBookMintStatus.WITHDRAWAL_STARTED,
            BuilderBookMintStatus.FUNDS_WITHDRAWN,
            BuilderBookMintStatus.REFUND_STARTED,
        )
        val names = mints.asSequence()
            .filter { it.status in refundCandidates && it.blueprint.issuePriceMinor > 0L }
            .map(BuilderBookMint::playerId)
            .distinct()
            .associateWith { Bukkit.getPlayer(it)?.takeIf(Player::isOnline)?.name }
        val offlineIds = names.filterValues { it == null }.keys
        if (offlineIds.isEmpty()) return recoverMints(coordinator, mints, names)
        val offlineData = runCatching { PaperOfflinePlayerData.capture(Bukkit.getServer()) }.getOrElse { failure ->
            warn("Builder-book recovery could not locate player data: type={}", BuilderToolsFailureType.of(failure))
            return recoverMints(coordinator, mints, names)
        }
        onStorage({ offlineData.names(offlineIds) }) { saved, failure ->
            if (closed) return@onStorage
            if (failure != null) {
                warn("Builder-book recovery name reads failed: type={}", BuilderToolsFailureType.of(failure))
            } else if (saved != null && saved.failures.isNotEmpty()) {
                warn("Builder-book recovery could not read {} requested player names", saved.failures.size)
            }
            recoverMints(coordinator, mints, names + saved?.names.orEmpty())
        }
    }

    private fun recoverMints(
        coordinator: BuilderBookMintCoordinator,
        mints: List<BuilderBookMint>,
        names: Map<UUID, String?>,
    ) {
        mints.forEach { mint ->
            coordinator.recover(mint, names[mint.playerId]) { result ->
                when (result) {
                    is BuilderBookMintResult.Issued -> Bukkit.getPlayer(mint.playerId)
                        ?.takeIf(Player::isOnline)
                        ?.let(::recoverDeliveries)
                    BuilderBookMintResult.PaymentRejected,
                    BuilderBookMintResult.Refunded,
                    -> releaseSource(sourceBookClaim(mint))
                    BuilderBookMintResult.ManualReview -> Unit
                    else -> warn(
                        "Builder-book mint recovery incomplete: transaction={} status={} result={}",
                        mint.transactionId,
                        mint.status,
                        result::class.simpleName,
                    )
                }
            }
        }
    }

    private fun recoverDeliveries(player: Player) {
        if (!registryReady || !player.isOnline || operationLocks.isRecoveryLocked(player.uniqueId)) return
        if (!deliveryRecoveries.add(player.uniqueId)) return
        val activeRegistry = registry ?: run {
            deliveryRecoveries -= player.uniqueId
            return
        }
        val localPending = localPendingBookInstances(player)
        if (localPending.isNotEmpty()) operationLocks.lockBook(player.uniqueId)
        activeRegistry.pendingDeliveries(player.uniqueId).whenComplete { deliveries, failure ->
            taskScope.runSync deliveryLookup@{
                if (!player.isOnline) {
                    deliveryRecoveries -= player.uniqueId
                    return@deliveryLookup
                }
                if (failure != null || deliveries == null) {
                    warn(
                        "Builder-book delivery lookup failed for {}: type={} result_present={}",
                        player.name,
                        BuilderToolsFailureType.of(failure),
                        deliveries != null,
                    )
                    deliveryRecoveries -= player.uniqueId
                    return@deliveryLookup
                }
                if (deliveries.isEmpty()) {
                    if (localPending.size == 1) {
                        reconcileLocalDeliveredBook(player, localPending.single()) {
                            deliveryRecoveries -= player.uniqueId
                        }
                    } else if (localPending.size > 1) {
                        deliveryWaitingForSpace -= player.uniqueId
                        error("Builder-book local delivery invariant failed for ${player.uniqueId}: ${localPending.size} pending items")
                        send(player, "book.manual-review")
                    } else {
                        deliveryRecoveries -= player.uniqueId
                    }
                    return@deliveryLookup
                }
                operationLocks.lockBook(player.uniqueId)
                if (deliveries.size != 1) {
                    deliveryWaitingForSpace -= player.uniqueId
                    error("Builder-book delivery invariant failed for ${player.uniqueId}: ${deliveries.size} pending instances")
                    send(player, "book.manual-review")
                    return@deliveryLookup
                }
                val delivery = deliveries.single()
                val instanceId = delivery.instance.instanceId
                if (localPending.isNotEmpty() && (localPending.size != 1 || localPending.single() != instanceId)) {
                    deliveryWaitingForSpace -= player.uniqueId
                    error(
                        "Builder-book pending item does not match authoritative delivery: " +
                            "player=${player.uniqueId} expected=$instanceId local=$localPending",
                    )
                    send(player, "book.manual-review")
                    return@deliveryLookup
                }
                val expectedData = registeredBookData(
                    delivery.blueprint,
                    instanceId,
                    delivery.instance.generation,
                    delivery.placement,
                )
                val existing = inventoryBooksWithInstance(player, instanceId)
                if (existing.size > 1 || (existing.size == 1 && existing.single().second != expectedData)) {
                    deliveryWaitingForSpace -= player.uniqueId
                    error("Builder-book recovered item conflicts with local inventory: player=${player.uniqueId} instance=$instanceId")
                    send(player, "book.manual-review")
                    return@deliveryLookup
                }
                if (existing.isEmpty()) {
                    val output = BuildBookItems.create(expectedData)
                    val draft = if (delivery.sourceInstanceId == null) {
                        inventoryBooks(player).singleOrNull { (_, item, candidate) ->
                            item.amount == 1 && candidate.draft && candidate.blueprintId == delivery.blueprint.blueprintId
                        }
                    } else {
                        null
                    }
                    if (draft != null) {
                        if (draft.second.amount > 1 && player.inventory.firstEmpty() == -1) {
                            waitForDeliverySpace(player)
                            deliveryRecoveries -= player.uniqueId
                            return@deliveryLookup
                        }
                        replaceOneBook(player, draft.first, draft.second, output)
                    } else {
                        if (player.inventory.firstEmpty() == -1) {
                            waitForDeliverySpace(player)
                            deliveryRecoveries -= player.uniqueId
                            return@deliveryLookup
                        }
                        check(player.inventory.addItem(output).isEmpty()) {
                            "Recovered builder book did not fit after preflight"
                        }
                    }
                    player.updateInventory()
                }
                operationLocks.lockBook(player.uniqueId)
                deliveryWaitingForSpace -= player.uniqueId
                markDelivered(
                    player = player,
                    instanceId = instanceId,
                    transactionId = delivery.instance.transactionId,
                    sourceClaim = delivery.sourceInstanceId?.let { sourceId ->
                        val serverName = ARC.serverName ?: run {
                            recoveryBlocked = true
                            error(
                                "Builder-book delivery recovery has no backend identity: " +
                                    "transaction=${delivery.instance.transactionId}",
                            )
                            return@let null
                        }
                        OneTimeUseClaim.acquired(
                            BuilderBookOneTimeUse.request(
                                instanceId = sourceId,
                                expectedGeneration = checkNotNull(delivery.sourceInstanceGeneration),
                                blueprintId = delivery.blueprint.blueprintId,
                                buildingId = delivery.blueprint.buildingId,
                                schematicSha256 = delivery.blueprint.schematicSha256,
                                operationId = delivery.instance.transactionId,
                                playerId = player.uniqueId,
                                serverName = serverName,
                            ),
                            newlyCreated = false,
                        )
                    },
                    recovered = true,
                    finished = { deliveryRecoveries -= player.uniqueId },
                )
            }
        }
    }

    private fun reconcileLocalDeliveredBook(player: Player, instanceId: UUID, finished: () -> Unit) {
        val activeRegistry = registry ?: return finished()
        activeRegistry.loadInstance(instanceId).whenComplete { instance, failure ->
            taskScope.runSync {
                if (failure != null) {
                    error(
                        "Builder-book local delivery reconciliation failed for $instanceId: " +
                            "type=${BuilderToolsFailureType.of(failure)}",
                    )
                    finished()
                } else if (instance == null) {
                    error("Builder-book local delivery instance is missing: $instanceId")
                    send(player, "book.manual-review")
                } else if (instance.status == BuilderBookInstanceStatus.AVAILABLE) {
                    verifyCompletedLocalDelivery(player, instance, finished)
                } else {
                    error("Builder-book local delivery state is ambiguous: instance=$instanceId status=${instance.status}")
                    send(player, "book.manual-review")
                }
            }
        }
    }

    private fun verifyCompletedLocalDelivery(
        player: Player,
        instance: BuilderBookInstance,
        finished: () -> Unit,
    ) {
        val activeRegistry = registry ?: return finished()
        activeRegistry.loadMint(instance.transactionId).whenComplete { mint, failure ->
            taskScope.runSync {
                if (!player.isOnline) {
                    finished()
                    return@runSync
                }
                if (failure != null) {
                    error(
                        "Builder-book completed delivery lookup failed for ${instance.instanceId}: " +
                            "type=${BuilderToolsFailureType.of(failure)}",
                    )
                    finished()
                    return@runSync
                }
                val expected = mint
                    ?.takeIf { it.status == BuilderBookMintStatus.COMPLETED && it.instanceId == instance.instanceId }
                    ?.let { registeredBookData(it.blueprint, instance.instanceId, instance.generation, it.placement) }
                val local = inventoryBooksWithInstance(player, instance.instanceId)
                if (
                    expected == null || local.size != 1 || local.single().second != expected ||
                    !completeLocalDelivery(player, instance.instanceId)
                ) {
                    error("Builder-book completed delivery item failed authoritative verification: instance=${instance.instanceId}")
                    send(player, "book.manual-review")
                    return@runSync
                }
                operationLocks.unlockBook(player.uniqueId)
                deliveryWaitingForSpace -= player.uniqueId
                send(player, "book.delivery-recovered")
                finished()
            }
        }
    }

    private fun reconcileReservations() {
        val activeRegistry = registry ?: return
        val serverName = ARC.serverName ?: return
        if (closed || !reservationScan.begin(registryReady, host.recoveryInProgress())) return
        activeRegistry.reservedForServer(serverName).whenComplete { reservations, failure ->
            taskScope.runSync {
                val live = reservationScan.finish()
                if (closed || ARC.serverName != serverName) return@runSync
                if (failure != null || reservations == null) {
                    recoveryBlocked = true
                    error(
                        "Builder-book reservation recovery failed: " +
                            "type=${BuilderToolsFailureType.of(failure)} result_present=${reservations != null}",
                    )
                    return@runSync
                }
                reservations.forEach { instance ->
                    val operationId = instance.reservationOperationId ?: return@forEach
                    if (operationId !in live) reconcileReservation(instance, serverName)
                }
            }
        }
    }

    private fun reconcileReservation(instance: BuilderBookInstance, serverName: String) {
        val activeRegistry = registry ?: return
        val operationId = instance.reservationOperationId ?: return
        val localRecord = host.localJournalRecord(operationId)
        val project = host.localConstructionProject(operationId)
        if (settleConstructionReservation(serverName, instance, project, localRecord?.plan)) return
        if (localRecord != null && localRecord.plan.bookInstanceId == instance.instanceId) {
            if (localRecord.phase == BuilderJournalPhase.COMMITTED) {
                activeRegistry.oneTimeUses.commit(BuilderBookOneTimeUse.claim(localRecord.plan, serverName))
                    .whenComplete { consumed, failure ->
                        taskScope.runSync {
                            if (
                                failure != null ||
                                (consumed != OneTimeUseCommitResult.COMMITTED &&
                                    consumed != OneTimeUseCommitResult.ALREADY_COMMITTED)
                            ) {
                                recoveryBlocked = true
                                error(
                                    "Builder-book committed reservation could not be consumed: $operationId " +
                                        "type=${BuilderToolsFailureType.of(failure)} result=$consumed",
                                )
                            }
                        }
                    }
            } else if (!host.awaitingPlayerRecovery(operationId)) {
                releaseRecoveredReservation(activeRegistry, instance)
            }
            return
        }
        activeRegistry.loadMint(operationId).whenComplete { mint, failure ->
            taskScope.runSync {
                if (failure != null) {
                    recoveryBlocked = true
                    error(
                        "Builder-book reservation owner lookup failed: $operationId " +
                            "type=${BuilderToolsFailureType.of(failure)}",
                    )
                } else if (mint != null && mint.sourceInstanceId == instance.instanceId) {
                    if (mint.status.terminal) releaseRecoveredReservation(activeRegistry, instance)
                } else {
                    releaseRecoveredReservation(activeRegistry, instance)
                }
            }
        }
    }

    private fun releaseRecoveredReservation(activeRegistry: BuilderBookRegistry, instance: BuilderBookInstance) {
        activeRegistry.loadBlueprint(instance.blueprintId).whenComplete { blueprint, loadFailure ->
            taskScope.runSync {
                if (loadFailure != null || blueprint == null) {
                    recoveryBlocked = true
                    error(
                        "Builder-book recovered reservation blueprint could not be loaded: ${instance.reservationOperationId}",
                        loadFailure ?: IllegalStateException("blueprint missing"),
                    )
                    return@runSync
                }
                val request = BuilderBookOneTimeUse.request(
                    instanceId = instance.instanceId,
                    expectedGeneration = instance.generation,
                    blueprintId = blueprint.blueprintId,
                    buildingId = blueprint.buildingId,
                    schematicSha256 = blueprint.schematicSha256,
                    operationId = checkNotNull(instance.reservationOperationId),
                    playerId = checkNotNull(instance.reservationPlayerId),
                    serverName = checkNotNull(instance.reservationServer),
                )
                val queue = releaseQueue ?: run {
                    recoveryBlocked = true
                    error("Builder-book release recovery queue is unavailable: ${instance.reservationOperationId}")
                    return@runSync
                }
                queue.request(OneTimeUseClaim.acquired(request, newlyCreated = false))
            }
        }
    }

    private fun playerMaterialsSummary(
        player: Player,
        requirements: List<ru.arc.autobuild.BuildBookMaterialRequirement>,
    ): Component {
        if (requirements.isEmpty()) return messages.render("book.player-materials.included", locale(player))
        val visible = requirements.take(config.bookPlayerMaterialsSummaryLimit)
        val summary = visible.map { requirement ->
            messages.literal("${requirement.amount}× ").append(
                BuilderMaterialPresentation.label(player, requirement.material),
            )
        }.reduce { left, right -> left.append(messages.literal(", ")).append(right) }
        val hidden = requirements.size - visible.size
        return if (hidden > 0) summary.append(messages.literal(" +$hidden")) else summary
    }

    private fun displayTitle(title: String): Component = messages.literal(BuildBookItems.compactTitle(title, 22))

    private fun formatMinor(amount: Long): String = String.format(Locale.US, "%,.2f", BuilderMoney.decimal(amount))

    private fun moneyLabel(formatted: String): Component =
        BuilderCurrencyPresentation.amountWithCoin(messages.literal(formatted))

    private fun replaceOneBook(player: Player, slot: Int, source: ItemStack, replacement: ItemStack) {
        if (source.amount == 1) {
            player.inventory.setItem(slot, replacement)
            return
        }
        if (player.inventory.firstEmpty() == -1) fail("book.inventory-full")
        player.inventory.setItem(slot, source.clone().also { it.amount = source.amount - 1 })
        check(player.inventory.addItem(replacement).isEmpty()) { "Owned build book did not fit after preflight" }
    }

    private fun <T> onStorage(action: () -> T, callback: (T?, Throwable?) -> Unit) {
        if (closed) return
        try {
            storageExecutor.execute {
                val result = runCatching(action)
                taskScope.runSync { callback(result.getOrNull(), result.exceptionOrNull()) }
            }
        } catch (failure: RejectedExecutionException) {
            taskScope.runSync { callback(null, failure) }
        }
    }

    private fun send(player: Player, path: String, values: Map<String, Component> = emptyMap()) {
        host.send(player, path, values)
    }

    private fun locale(player: Player): String = BuilderLocalePolicy.localeTag(player)

    private fun fail(path: String, values: Map<String, Component> = emptyMap()): Nothing =
        throw BuilderUserFailure(path, values)

    /** Native admission closes first; the runtime closes SQL after its accepted disk writes finish. */
    override fun close() {
        if (closed) return
        closed = true
        schematicRequests.close()
        quoteRequests.close()
        auctionCoordinator?.close()
        statusVerifier?.close()
        drafts.close()
        releaseQueue?.close()
        pendingMints.clear()
        deliveryWaitingForSpace.clear()
        deliveryRecoveries.clear()
        mintCoordinator?.clear()
    }

    /** Storage-only terminal work; does not wait for any Paper callback. */
    fun closeRegistry() {
        registry?.close()
    }
}
