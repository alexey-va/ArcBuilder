package ru.arc.buildertools

import dev.unnm3d.rediseconomy.api.RedisEconomyAPI
import dev.unnm3d.rediseconomy.currency.Currency
import dev.unnm3d.rediseconomy.transaction.EconomyExchange
import dev.unnm3d.rediseconomy.transaction.Transaction
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.nbt.BinaryTagIO
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.milkbowl.vault.economy.EconomyResponse
import org.bukkit.Bukkit
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.arc.paper.player.PaperOfflinePlayerData
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Path
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class BuilderBookMintCoordinatorTest : StringSpec({
    "successful mint withdraws once and creates one pending-delivery instance" {
        val fixture = MintFixture()
        var result: BuilderBookMintResult? = null

        fixture.coordinator.mint(fixture.intent()) { result = it }

        result shouldBe BuilderBookMintResult.Issued(fixture.registry.records.single())
        fixture.wallet.withdrawals shouldBe 1
        fixture.wallet.balanceMinor shouldBe 885L
        fixture.registry.records.single().status shouldBe BuilderBookMintStatus.ISSUED
    }

    "zero-price mint succeeds without an available economy provider" {
        val fixture = MintFixture().also { it.wallet.available = false }
        val paid = fixture.intent()
        val free = paid.copy(
            blueprint = paid.blueprint.copy(
                materialCostMinor = 0L,
                constructionFeeMinor = 0L,
                issuePriceMinor = 0L,
            ).validated(),
        ).validated()
        var result: BuilderBookMintResult? = null

        fixture.coordinator.mint(free) { result = it }

        result shouldBe BuilderBookMintResult.Issued(fixture.registry.records.single())
        fixture.wallet.withdrawals shouldBe 0
        fixture.wallet.deposits shouldBe 0
        fixture.wallet.balanceMinor shouldBe 1_000L
        fixture.registry.records.single().status shouldBe BuilderBookMintStatus.ISSUED
    }

    "zero-price issue failure records a refund without calling the wallet" {
        val fixture = MintFixture().also {
            it.wallet.available = false
            it.registry.issueFails = true
        }
        val paid = fixture.intent()
        val free = paid.copy(
            blueprint = paid.blueprint.copy(
                materialCostMinor = 0L,
                constructionFeeMinor = 0L,
                issuePriceMinor = 0L,
            ).validated(),
        ).validated()
        var result: BuilderBookMintResult? = null

        fixture.coordinator.mint(free) { result = it }

        result shouldBe BuilderBookMintResult.Refunded
        fixture.wallet.withdrawals shouldBe 0
        fixture.wallet.deposits shouldBe 0
        fixture.registry.records.single().status shouldBe BuilderBookMintStatus.REFUNDED
    }

    "insufficient funds cancel before any provider mutation" {
        val fixture = MintFixture().also { it.wallet.balanceMinor = 100L }
        var result: BuilderBookMintResult? = null

        fixture.coordinator.mint(fixture.intent()) { result = it }

        result shouldBe BuilderBookMintResult.InsufficientFunds
        fixture.wallet.withdrawals shouldBe 0
        fixture.registry.records.single().status shouldBe BuilderBookMintStatus.CANCELLED
    }

    "ambiguous withdrawal is quarantined and blocks another mint for the player" {
        val fixture = MintFixture().also { it.wallet.ambiguousWithdrawal = true }
        var first: BuilderBookMintResult? = null
        var second: BuilderBookMintResult? = null

        fixture.coordinator.mint(fixture.intent()) { first = it }
        fixture.coordinator.mint(fixture.intent()) { second = it }

        first shouldBe BuilderBookMintResult.ManualReview
        second shouldBe BuilderBookMintResult.Busy
        fixture.wallet.withdrawals shouldBe 1
        fixture.registry.records.single().status shouldBe BuilderBookMintStatus.MANUAL_REVIEW
    }

    "failed instance issue refunds the exact charge once" {
        val fixture = MintFixture().also { it.registry.issueFails = true }
        var result: BuilderBookMintResult? = null

        fixture.coordinator.mint(fixture.intent()) { result = it }

        result shouldBe BuilderBookMintResult.Refunded
        fixture.wallet.withdrawals shouldBe 1
        fixture.wallet.deposits shouldBe 1
        fixture.wallet.balanceMinor shouldBe 1_000L
        fixture.registry.records.single().status shouldBe BuilderBookMintStatus.REFUNDED
    }

    "restart recovery uses provider history and never charges a second time" {
        val fixture = MintFixture()
        val prepared = fixture.intent()
        val started = prepared.copy(
            status = BuilderBookMintStatus.WITHDRAWAL_STARTED,
            updatedAtMillis = prepared.updatedAtMillis + 1,
            balanceBeforeMinor = 1_000L,
        ).validated()
        fixture.registry.records += started
        fixture.wallet.historyFound = true
        fixture.wallet.balanceMinor = 885L
        var result: BuilderBookMintResult? = null

        fixture.coordinator.recover(started) { result = it }

        result shouldBe BuilderBookMintResult.Issued(fixture.registry.records.single())
        fixture.wallet.withdrawals shouldBe 0
        fixture.registry.records.single().status shouldBe BuilderBookMintStatus.ISSUED
    }

    "restart recovery cancels when exhaustive history has no withdrawal and balance is unchanged" {
        val fixture = MintFixture()
        val prepared = fixture.intent()
        val started = prepared.copy(
            status = BuilderBookMintStatus.WITHDRAWAL_STARTED,
            updatedAtMillis = prepared.updatedAtMillis + 1,
            balanceBeforeMinor = 1_000L,
        ).validated()
        fixture.registry.records += started
        var result: BuilderBookMintResult? = null

        fixture.coordinator.recover(started) { result = it }

        result shouldBe BuilderBookMintResult.PaymentRejected
        fixture.wallet.withdrawals shouldBe 0
        fixture.registry.records.single().status shouldBe BuilderBookMintStatus.CANCELLED
    }

    "restart recovery quarantines an incomplete history window without mutating money" {
        val fixture = MintFixture().also { it.wallet.historyExhaustive = false }
        val prepared = fixture.intent()
        val started = prepared.copy(
            status = BuilderBookMintStatus.WITHDRAWAL_STARTED,
            updatedAtMillis = prepared.updatedAtMillis + 1,
            balanceBeforeMinor = 1_000L,
        ).validated()
        fixture.registry.records += started
        var result: BuilderBookMintResult? = null

        fixture.coordinator.recover(started) { result = it }

        result shouldBe BuilderBookMintResult.ManualReview
        fixture.wallet.withdrawals shouldBe 0
        fixture.wallet.deposits shouldBe 0
        fixture.registry.records.single().status shouldBe BuilderBookMintStatus.MANUAL_REVIEW
    }
})

class RedisEconomyBuilderBookWalletTest {
    @TempDir
    lateinit var playerData: Path

    @Test
    fun `online mint debits the payer without replacing another indexed name`() {
        MockBukkitTestRuntime.open().use { paper ->
            val player = paper.server.addPlayer("AdaBuilder")
            val fixture = MintFixture(player.uniqueId)
            val economy = IndexedEconomy(player.uniqueId, player.name)
            val otherId = UUID.randomUUID()
            economy.names["vault"] = otherId
            var result: BuilderBookMintResult? = null

            fixture.coordinator(economy.wallet).mint(fixture.intent()) { result = it }

            result shouldBe BuilderBookMintResult.Issued(fixture.registry.records.single())
            economy.balanceMinor shouldBe 885L
            economy.mutations shouldBe listOf(player.name to -115L)
            economy.names shouldBe mapOf(player.name to player.uniqueId, "vault" to otherId)
        }
    }

    @Test
    fun `an explicit rejection cancels the debit but an unconfirmed call retains the mint for review`() {
        MockBukkitTestRuntime.open().use { paper ->
            val buyer = paper.server.addPlayer("DeniedBuyer")
            for (uncertain in listOf(false, true)) {
                val fixture = MintFixture(buyer.uniqueId)
                val economy = IndexedEconomy(buyer.uniqueId, buyer.name)
                economy.refuseWithdrawal(uncertain)
                val results = mutableListOf<BuilderBookMintResult>()
                fixture.coordinator(economy.wallet).mint(fixture.intent(), results::add)

                val record = fixture.registry.records.single()
                record.status shouldBe if (uncertain) BuilderBookMintStatus.MANUAL_REVIEW else BuilderBookMintStatus.CANCELLED
                record.evidence shouldBe if (uncertain) "provider_threw" else "provider_rejected"
                results.single() shouldBe if (uncertain) BuilderBookMintResult.ManualReview else BuilderBookMintResult.PaymentRejected
                economy.balanceMinor shouldBe 1_000L
                economy.mutations shouldBe emptyList()
                economy.verifyOneWithdrawal(buyer.name)
            }
        }
    }

    @Test
    fun `failed issuance refunds the exact payer after disconnect`() {
        MockBukkitTestRuntime.open().use { paper ->
            val player = paper.server.addPlayer("AdaBuilder")
            val fixture = MintFixture(player.uniqueId)
            val economy = IndexedEconomy(player.uniqueId, player.name)
            val pendingIssue = CompletableFuture<BuilderBookMint>()
            fixture.registry.deferredIssue = pendingIssue
            var result: BuilderBookMintResult? = null

            fixture.coordinator(economy.wallet).mint(fixture.intent()) { result = it }

            fixture.registry.records.single().status shouldBe BuilderBookMintStatus.FUNDS_WITHDRAWN
            economy.balanceMinor shouldBe 885L
            player.disconnect()
            Bukkit.getPlayer(player.uniqueId) shouldBe null
            pendingIssue.completeExceptionally(IllegalStateException("fixture issue failure"))

            result shouldBe BuilderBookMintResult.Refunded
            fixture.registry.records.single().status shouldBe BuilderBookMintStatus.REFUNDED
            economy.balanceMinor shouldBe 1_000L
            economy.mutations shouldBe listOf(player.name to -115L, player.name to 115L)
            economy.names shouldBe mapOf(player.name to player.uniqueId)
        }
    }

    @Test
    fun `restart uses the UUID player file to refund a durable debit absent from refund history`() {
        MockBukkitTestRuntime.open().use {
            val fixture = MintFixture()
            val name = "ColdBuilder"
            val economy = IndexedEconomy(fixture.playerId, name)
            economy.balanceMinor = 885L
            val started = fixture.withdrawnMint().copy(
                status = BuilderBookMintStatus.REFUND_STARTED,
                refundBalanceBeforeMinor = 885L,
            ).validated()
            fixture.registry.records += started
            economy.recordWithdrawal(started)
            val tag = CompoundBinaryTag.builder()
                .put("bukkit", CompoundBinaryTag.builder().putString("lastKnownName", name).build())
                .build()
            BinaryTagIO.writer().write(tag, playerData.resolve("${fixture.playerId}.dat"), BinaryTagIO.Compression.GZIP)
            val savedName = Executors.newSingleThreadExecutor().use { worker ->
                worker.submit<String?> {
                    PaperOfflinePlayerData(playerData).names(listOf(fixture.playerId)).names[fixture.playerId]
                }.get(5, TimeUnit.SECONDS)
            }
            Bukkit.getPlayer(fixture.playerId) shouldBe null
            var result: BuilderBookMintResult? = null

            fixture.coordinator(economy.wallet).recover(started, savedName) { result = it }

            result shouldBe BuilderBookMintResult.Refunded
            fixture.registry.records.single().status shouldBe BuilderBookMintStatus.REFUNDED
            economy.balanceMinor shouldBe 1_000L
            economy.mutations shouldBe listOf(name to 115L)
            economy.names shouldBe mapOf(name to fixture.playerId)
        }
    }

    @Test
    fun `a pending new purchase cannot block recovery when the offline name read resumes`() {
        MockBukkitTestRuntime.open().use {
            val fixture = MintFixture()
            val name = "ColdBuilder"
            val economy = IndexedEconomy(fixture.playerId, name)
            economy.balanceMinor = 885L
            val withdrawn = fixture.withdrawnMint()
            fixture.registry.records += withdrawn
            val pendingIssue = CompletableFuture<BuilderBookMint>()
            val pendingLookup = CompletableFuture<Boolean>()
            fixture.registry.deferredIssue = pendingIssue
            fixture.registry.deferredOpenMint = pendingLookup
            val coordinator = fixture.coordinator(economy.wallet)
            val pendingNameRead = CompletableFuture<String>()
            var recovery: BuilderBookMintResult? = null
            var purchase: BuilderBookMintResult? = null
            var repeatedPurchase: BuilderBookMintResult? = null
            pendingNameRead.thenAccept { savedName ->
                coordinator.recover(withdrawn, savedName) { recovery = it }
            }

            coordinator.mint(fixture.intent()) { purchase = it }
            coordinator.mint(fixture.intent()) { repeatedPurchase = it }
            purchase shouldBe null
            repeatedPurchase shouldBe BuilderBookMintResult.Busy
            pendingNameRead.complete(name)

            recovery shouldBe null
            pendingLookup.complete(true)
            purchase shouldBe BuilderBookMintResult.Busy
            pendingIssue.completeExceptionally(IllegalStateException("fixture issue failure"))
            recovery shouldBe BuilderBookMintResult.Refunded
            fixture.registry.records.single().status shouldBe BuilderBookMintStatus.REFUNDED
            economy.balanceMinor shouldBe 1_000L
            economy.mutations shouldBe listOf(name to 115L)
        }
    }

    @Test
    fun `vault can be the authenticated payer name`() = verifyAuthenticatedName("vault")

    @Test
    fun `null can be the authenticated payer name`() = verifyAuthenticatedName("null")

    private fun verifyAuthenticatedName(name: String) {
        MockBukkitTestRuntime.open().use { paper ->
            val player = paper.server.addPlayer(name)
            val fixture = MintFixture(player.uniqueId)
            val economy = IndexedEconomy(player.uniqueId, null)
            val pendingIssue = CompletableFuture<BuilderBookMint>()
            fixture.registry.deferredIssue = pendingIssue
            var result: BuilderBookMintResult? = null

            fixture.coordinator(economy.wallet).mint(fixture.intent()) { result = it }

            fixture.registry.records.single().status shouldBe BuilderBookMintStatus.FUNDS_WITHDRAWN
            economy.names shouldBe mapOf(name to player.uniqueId)
            player.disconnect()
            pendingIssue.completeExceptionally(IllegalStateException("fixture issue failure"))

            result shouldBe BuilderBookMintResult.Refunded
            economy.balanceMinor shouldBe 1_000L
            economy.mutations shouldBe listOf(name to -115L, name to 115L)
            economy.names shouldBe mapOf(name to player.uniqueId)
        }
    }

    @Test
    fun `restart refund never overwrites a saved name now held by another payer`() {
        MockBukkitTestRuntime.open().use {
            val fixture = MintFixture()
            val oldName = "FormerBuilder"
            val otherId = UUID.randomUUID()
            val economy = IndexedEconomy(fixture.playerId, null)
            economy.names[oldName] = otherId
            economy.balanceMinor = 885L
            val withdrawn = fixture.withdrawnMint()
            fixture.registry.records += withdrawn
            fixture.registry.issueFails = true
            val reviewed = mutableListOf<BuilderBookMint>()
            var result: BuilderBookMintResult? = null

            fixture.coordinator(economy.wallet, reviewed::add).recover(withdrawn, oldName) { result = it }

            result shouldBe BuilderBookMintResult.ManualReview
            val held = fixture.registry.records.single()
            held.status shouldBe BuilderBookMintStatus.MANUAL_REVIEW
            held.evidence shouldBe "provider_player_name_owner_mismatch"
            reviewed shouldBe listOf(held)
            economy.balanceMinor shouldBe 885L
            economy.mutations shouldBe emptyList()
            economy.names shouldBe mapOf(oldName to otherId)
        }
    }

    @Test
    fun `restart refund with no verified name keeps the claim held and never calls the provider`() {
        MockBukkitTestRuntime.open().use {
            val fixture = MintFixture()
            val economy = IndexedEconomy(fixture.playerId, null)
            val staleAliases = mapOf("vault" to fixture.playerId, "null" to fixture.playerId)
            economy.names.putAll(staleAliases)
            economy.balanceMinor = 885L
            val withdrawn = fixture.withdrawnMint()
            fixture.registry.records += withdrawn
            fixture.registry.issueFails = true
            val reviewed = mutableListOf<BuilderBookMint>()
            var result: BuilderBookMintResult? = null

            fixture.coordinator(economy.wallet, reviewed::add).recover(withdrawn) { result = it }

            result shouldBe BuilderBookMintResult.ManualReview
            val held = fixture.registry.records.single()
            held.status shouldBe BuilderBookMintStatus.MANUAL_REVIEW
            held.evidence shouldBe "provider_player_name_unavailable"
            held.refundBalanceBeforeMinor shouldBe 885L
            reviewed shouldBe listOf(held)
            economy.balanceMinor shouldBe 885L
            economy.mutations shouldBe emptyList()
            economy.names shouldBe staleAliases
        }
    }
}

private class IndexedEconomy(private val playerId: UUID, playerName: String?) {
    var balanceMinor = 1_000L
    val names = mutableMapOf<String, UUID>().apply { playerName?.let { put(it, playerId) } }
    val mutations = mutableListOf<Pair<String, Long>>()

    private val transactionHistory = mockk<EconomyExchange>()
    private val currency = mockk<Currency> {
        every { currencyName } returns "vault"
        every { transactionTax } returns 0.0
        every { shouldSaveTransactions() } returns true
        every { getBalance(playerId) } answers { BuilderMoney.toProviderDouble(balanceMinor) }
        every { withdrawPlayer(playerId, any(), any(), any()) } answers { mutate(secondArg(), -thirdArg<Double>()) }
        every { depositPlayer(playerId, any(), any(), any()) } answers { mutate(secondArg(), thirdArg()) }
    }
    private val api = mockk<RedisEconomyAPI> {
        every { defaultCurrency } returns currency
        every { exchange } returns transactionHistory
        every { getUUIDFromUsernameCache(any()) } answers { names[firstArg()] }
    }
    val wallet = RedisEconomyBuilderBookWallet { api }

    fun refuseWithdrawal(uncertain: Boolean) {
        every { currency.withdrawPlayer(playerId, any(), any(), any()) } answers {
            if (uncertain) error("response lost")
            EconomyResponse(0.0, BuilderMoney.toProviderDouble(balanceMinor), EconomyResponse.ResponseType.FAILURE, "denied")
        }
    }

    fun verifyOneWithdrawal(name: String) {
        io.mockk.verify(exactly = 1) { currency.withdrawPlayer(playerId, name, 1.15, any()) }
        io.mockk.verify(exactly = 0) { currency.depositPlayer(any<UUID>(), any(), any(), any()) }
    }

    fun recordWithdrawal(mint: BuilderBookMint) {
        val withdrawal = mockk<Transaction> {
            every { timestamp } returns mint.createdAtMillis
            every { currencyName } returns "vault"
            every { reason } returns "arc-builder-book:${mint.transactionId}"
            every { amount } returns -1.15
        }
        every { transactionHistory.getTransactions(any(), any()) } returns
            CompletableFuture.completedFuture(TreeMap(mapOf(1L to withdrawal)))
    }

    private fun mutate(name: String, delta: Double): EconomyResponse {
        val minor = BuilderMoney.signedFromProvider(delta)
        mutations += name to minor
        names[name] = playerId
        balanceMinor += minor
        return EconomyResponse(delta, BuilderMoney.toProviderDouble(balanceMinor), EconomyResponse.ResponseType.SUCCESS, null)
    }
}

private class MintFixture(val playerId: UUID = UUID.randomUUID()) {
    val registry = FakeBookRegistry()
    val wallet = FakeBookWallet()
    val coordinator = coordinator(wallet)

    fun coordinator(wallet: BuilderBookWallet, onManualReview: (BuilderBookMint) -> Unit = {}) =
        BuilderBookMintCoordinator(registry, wallet, { it() }, clock = { registry.clock++ }, onManualReview = onManualReview)

    fun withdrawnMint(): BuilderBookMint {
        val prepared = intent()
        return prepared.copy(
            status = BuilderBookMintStatus.FUNDS_WITHDRAWN,
            updatedAtMillis = prepared.updatedAtMillis + 1,
            balanceBeforeMinor = 1_000L,
            balanceAfterMinor = 885L,
        ).validated()
    }

    fun intent(): BuilderBookMint {
        val now = registry.clock++
        val blueprint = BuilderBookBlueprint(
            blueprintId = UUID.randomUUID(),
            creatorId = playerId,
            creatorName = "Builder",
            title = "Дом",
            buildingId = "player-${playerId.toString().replace("-", "")}-${UUID.randomUUID().toString().take(8)}.schem",
            contentSha256 = "a".repeat(64),
            schematicSha256 = "b".repeat(64),
            blockCount = 10,
            materialTypes = 2,
            materialItems = 10,
            materialCostMinor = 100L,
            constructionFeeMinor = 15L,
            issuePriceMinor = 115L,
            createdAtMillis = now,
        ).validated()
        return BuilderBookMint(
            transactionId = UUID.randomUUID(),
            kind = BuilderBookMintKind.CREATE,
            playerId = playerId,
            blueprint = blueprint,
            instanceId = UUID.randomUUID(),
            placement = BuilderBookPlacement(0, 0, 0, 0),
            createdAtMillis = now,
        ).validated()
    }
}

private class FakeBookWallet : BuilderBookWallet {
    override var available = true
    var balanceMinor = 1_000L
    var withdrawals = 0
    var deposits = 0
    var ambiguousWithdrawal = false
    var historyFound = false
    var historyAvailable = true
    var historyExhaustive = true

    override fun balanceMinor(playerId: UUID): Long = balanceMinor

    override fun withdraw(
        playerId: UUID,
        amountMinor: Long,
        reason: String,
        expectedBalanceBeforeMinor: Long,
    ): BuilderBookMoneyEvidence {
        withdrawals++
        if (ambiguousWithdrawal) {
            balanceMinor -= amountMinor / 2
            return BuilderBookMoneyEvidence(null, true, balanceMinor, "provider_threw")
        }
        balanceMinor -= amountMinor
        return BuilderBookMoneyEvidence(true, true, balanceMinor)
    }

    override fun deposit(
        playerId: UUID,
        amountMinor: Long,
        reason: String,
        expectedBalanceBeforeMinor: Long,
        offlinePlayerName: String?,
    ): BuilderBookMoneyEvidence {
        deposits++
        balanceMinor += amountMinor
        return BuilderBookMoneyEvidence(true, true, balanceMinor)
    }

    override fun findTransaction(
        playerId: UUID,
        amountMinor: Long,
        reason: String,
        notBeforeMillis: Long,
    ): CompletableFuture<BuilderBookProviderTransaction> = CompletableFuture.completedFuture(
        BuilderBookProviderTransaction(
            if (historyFound) "provider-fixture" else null,
            historyAvailable,
            historyExhaustive,
        ),
    )
}

private class FakeBookRegistry : BuilderBookRegistry {
    val records = mutableListOf<BuilderBookMint>()
    var issueFails = false
    var deferredIssue: CompletableFuture<BuilderBookMint>? = null
    var deferredOpenMint: CompletableFuture<Boolean>? = null
    var clock = 1L

    override fun initialize() = CompletableFuture.completedFuture(Unit)

    override fun prepareMint(mint: BuilderBookMint): CompletableFuture<Boolean> {
        records += mint
        return CompletableFuture.completedFuture(true)
    }

    override fun hasOpenMint(playerId: UUID): CompletableFuture<Boolean> =
        deferredOpenMint ?: CompletableFuture.completedFuture(records.any { it.playerId == playerId && !it.status.terminal })

    override fun transitionMint(expected: BuilderBookMint, next: BuilderBookMint): CompletableFuture<BuilderBookMint?> {
        val index = records.indexOf(expected)
        if (index < 0) return CompletableFuture.completedFuture(records.firstOrNull { it == next })
        records[index] = next
        return CompletableFuture.completedFuture(next)
    }

    override fun issuePaidMint(transactionId: UUID, now: Long): CompletableFuture<BuilderBookMint> {
        deferredIssue?.let { return it }
        if (issueFails) return CompletableFuture.failedFuture(IllegalStateException("fixture issue failure"))
        val index = records.indexOfFirst { it.transactionId == transactionId }
        val issued = records[index].advance(BuilderBookMintStatus.ISSUED, now, "instance_pending_delivery")
        records[index] = issued
        return CompletableFuture.completedFuture(issued)
    }

    override fun loadMint(transactionId: UUID): CompletableFuture<BuilderBookMint?> =
        CompletableFuture.completedFuture(records.firstOrNull { it.transactionId == transactionId })

    override fun markDelivered(instanceId: UUID, transactionId: UUID, now: Long) = CompletableFuture.completedFuture(true)
    override fun loadBlueprint(blueprintId: UUID) = CompletableFuture.completedFuture<BuilderBookBlueprint?>(null)
    override fun loadInstance(instanceId: UUID) = CompletableFuture.completedFuture<BuilderBookInstance?>(null)
    override fun pendingDeliveries(playerId: UUID) =
        CompletableFuture.completedFuture<List<BuilderBookDelivery>>(emptyList())
    override fun openMints() = CompletableFuture.completedFuture(records.filter { !it.status.terminal })
    override fun reservedForServer(serverName: String) = CompletableFuture.completedFuture<List<BuilderBookInstance>>(emptyList())
    override fun reserveForAuction(
        instanceId: UUID,
        expectedGeneration: Int,
        expectedBlueprintId: UUID,
        expectedBuildingId: String,
        expectedSchematicSha256: String,
        leaseId: UUID,
        sellerId: UUID,
        serverName: String,
        now: Long,
    ) = CompletableFuture.completedFuture<BuilderBookAuctionReservationResult>(BuilderBookAuctionReservationResult.Missing)
    override fun releaseFromAuction(instanceId: UUID, leaseId: UUID) = CompletableFuture.completedFuture(false)
    override fun closeAuctionLease(instanceId: UUID, leaseId: UUID, serverName: String) = CompletableFuture.completedFuture(false)
    override fun beginAuctionTransfer(
        instanceId: UUID,
        leaseId: UUID,
        recipientId: UUID,
        serverName: String,
        now: Long,
    ) = CompletableFuture.completedFuture<BuilderBookAuctionTransferResult>(BuilderBookAuctionTransferResult.Rejected)
    override fun completeAuctionTransfer(
        instanceId: UUID,
        leaseId: UUID,
        recipientId: UUID,
        generation: Int,
    ) = CompletableFuture.completedFuture(false)
    override fun listedForServer(serverName: String) = CompletableFuture.completedFuture<List<BuilderBookInstance>>(emptyList())
    override fun close() = Unit
}
