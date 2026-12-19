package ru.ruscrafting.votes.reward

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Server
import org.bukkit.entity.Player
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.TestTaskScheduler
import ru.arc.network.NetworkPlayerName
import ru.arc.onetime.OneTimeUseAbandonResult
import ru.arc.onetime.OneTimeUseClaim
import ru.arc.onetime.OneTimeUseClaimRequest
import ru.arc.onetime.OneTimeUseClaimResult
import ru.arc.onetime.OneTimeUseCommitResult
import ru.arc.onetime.OneTimeUseLedger
import ru.arc.onetime.OneTimeUseReleaseResult
import ru.arc.onetime.OneTimeUseScope
import ru.ruscrafting.votes.config.ArcVotesSettings
import ru.ruscrafting.votes.config.MonitoringSource
import ru.ruscrafting.votes.config.RewardComponentSettings
import ru.ruscrafting.votes.config.RewardSettings
import ru.ruscrafting.votes.live.VoteLiveConfiguration
import ru.ruscrafting.votes.live.VoteLiveState
import ru.ruscrafting.votes.domain.AuthenticatedVote
import ru.ruscrafting.votes.domain.RewardProvider
import ru.ruscrafting.votes.domain.RewardState
import ru.ruscrafting.votes.domain.VoteEvent
import ru.ruscrafting.votes.domain.VoteRecordResult
import ru.ruscrafting.votes.domain.VoteRewardBundle
import ru.ruscrafting.votes.domain.VoteRewardComponent
import ru.ruscrafting.votes.storage.VoteRepository
import ru.ruscrafting.votes.storage.VoteHistoryLookup
import ru.ruscrafting.votes.status.VoteDailyStatusService
import ru.ruscrafting.votes.text.VoteLocale
import java.math.BigDecimal
import java.time.Instant
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

class VoteRewardServiceTest : FreeSpec({
    "periodic reconciliation batches online player names without a rejoin" {
        val scheduler = TestTaskScheduler()
        val player = player("OnlineSteve")
        val server = mockk<Server>()
        every { server.onlinePlayers } returns mutableListOf(player)
        val event = voteEvent("OnlineSteve")
        val repository = RecordingRepository(pending = listOf(event))
        val deposited = mutableListOf<String>()
        var nano = 0L
        val service = service(server, scheduler, repository, RecordingLedger(), VoteRewardDepositor { _, component ->
            deposited += component.key
            RewardDepositResult.APPLIED
        }, nanoTime = { nano })

        service.start()
        scheduler.tick(3)
        repository.polledNames.single().map { it.value } shouldContainExactly listOf("OnlineSteve")
        repeat(16) { scheduler.tick() }
        deposited shouldContainExactly listOf("standard", "premium")
        repository.granted shouldContainExactly listOf(event.id)

        nano = 5_000_000_000L
        scheduler.advanceMs(5_000)
        scheduler.tick(3)
        repository.polledNames.size shouldBe 2
        repository.singlePlayerLookups shouldBe 0
    }

    "poll player capture and another native consumer share one tick budget" {
        val scheduler = TestTaskScheduler()
        val tasks = LifecycleTaskScope(scheduler)
        val work = BudgetedTaskQueue(tasks, maximumSteps = 1)
        val reads = AtomicInteger()
        val players = (1..3).map { index -> player("Player$index").also { candidate ->
            every { candidate.name } answers { reads.incrementAndGet(); "Player$index" }
        } }
        val server = mockk<Server>()
        every { server.onlinePlayers } returns players
        val repository = RecordingRepository()
        val service = service(server, scheduler, repository, RecordingLedger(), VoteRewardDepositor { _, _ ->
            RewardDepositResult.APPLIED
        }, maximumOnlinePlayerBatch = 3, nativeWork = work)
        try {
            service.pollOnlinePlayers()
            val other = work.call({ true }) { reads.incrementAndGet() }
            reads.get() shouldBe 0
            repeat(12) {
                val before = reads.get()
                scheduler.tick()
                (reads.get() - before <= 1) shouldBe true
            }
            other.isDone shouldBe true
            repository.polledNames.single().size shouldBe 3
        } finally { service.close(); work.close(); tasks.close() }
    }

    "a synchronous poll lookup failure does not wedge future polling" {
        val scheduler = TestTaskScheduler()
        val player = player("OnlineSteve")
        val server = mockk<Server>()
        every { server.onlinePlayers } returns mutableListOf(player)
        val repository = RecordingRepository(pollFailure = true)
        val service = service(server, scheduler, repository, RecordingLedger(), VoteRewardDepositor { _, _ ->
            RewardDepositResult.APPLIED
        })

        service.pollOnlinePlayers()
        scheduler.tick(3)
        repository.pollFailure = false
        service.pollOnlinePlayers()
        scheduler.tick(3)

        repository.polledNames.size shouldBe 1
    }

    "a synchronous join lookup failure does not wedge future delivery" {
        val scheduler = TestTaskScheduler()
        val player = player("Steve")
        val server = mockk<Server>()
        every { server.onlinePlayers } returns mutableListOf(player)
        val repository = RecordingRepository(singleLookupFailure = true)
        val service = service(server, scheduler, repository, RecordingLedger(), VoteRewardDepositor { _, _ ->
            RewardDepositResult.APPLIED
        })

        service.deliverPending(player)
        repository.singleLookupFailure = false
        service.deliverPending(player)

        repository.singlePlayerLookups shouldBe 1
    }

    "pending join replay publishes the persisted vote id for the exact player" {
        val scheduler = TestTaskScheduler()
        val player = player("OfflineSteve")
        val server = mockk<Server>()
        every { server.onlinePlayers } returns mutableListOf(player)
        val event = voteEvent("OfflineSteve")
        val repository = RecordingRepository(pending = listOf(event))
        val confirmed = mutableListOf<Pair<UUID, UUID>>()
        val service = service(
            server,
            scheduler,
            repository,
            RecordingLedger(),
            VoteRewardDepositor { _, _ -> RewardDepositResult.APPLIED },
            onConfirmed = { vote, playerId -> confirmed += vote.id to playerId },
        )

        service.deliverPending(player)
        repeat(16) { scheduler.tick() }

        confirmed shouldContainExactly listOf(event.id to player.uniqueId)
    }

    "a durable non-reward event updates status while its player is offline" {
        val scheduler = TestTaskScheduler()
        val server = mockk<Server>()
        every { server.onlinePlayers } returns emptyList()
        val playerName = NetworkPlayerName.of("OfflineSteve")
        val now = Instant.parse("2026-08-31T12:00:00Z")
        val historyResult = CompletableFuture<Map<MonitoringSource, Instant>>()
        val dailyStatus = VoteDailyStatusService(
            VoteHistoryLookup { _, _, _ -> historyResult },
            java.time.Clock.fixed(now, java.time.ZoneOffset.UTC),
        )
        val settings = testSettings()
        every { settings.reward } returns rewardSettings().copy(enabled = false)
        val live = VoteLiveState(
            VoteLiveConfiguration(settings, mockk(relaxed = true), dailyStatus, null, null, true, true),
        )
        val service = VoteRewardService(
            server,
            LifecycleTaskScope(scheduler),
            RecordingRepository(),
            RecordingLedger(),
            live::current,
            Logger.getAnonymousLogger().apply { level = Level.OFF },
            BudgetedTaskQueue(LifecycleTaskScope(scheduler)),
            LifecycleTaskScope(scheduler),
        )
        val lookup = dailyStatus.find(playerName)
        val event = voteEvent("OfflineSteve", MonitoringSource.HOTMC).copy(
            vote = voteEvent("OfflineSteve", MonitoringSource.HOTMC).vote.copy(occurredAt = now),
            receivedAt = now,
            reward = null,
            rewardState = RewardState.NONE,
        )

        service.onDurableEvent(event)
        scheduler.tick()
        historyResult.complete(emptyMap())

        lookup.join() shouldBe setOf(MonitoringSource.HOTMC)
    }

    "periodic reconciliation rotates bounded batches and tolerates a shrinking online list" {
        val scheduler = TestTaskScheduler()
        val players = mutableListOf(player("First"), player("Second"), player("Third"))
        val server = mockk<Server>()
        every { server.onlinePlayers } answers { players }
        val event = voteEvent("Third")
        val repository = RecordingRepository(pending = listOf(event))
        val deposited = mutableListOf<String>()
        val service = service(server, scheduler, repository, RecordingLedger(), VoteRewardDepositor { recipient, _ ->
            deposited += recipient.name
            RewardDepositResult.APPLIED
        }, maximumOnlinePlayerBatch = 2)

        repeat(2) {
            service.pollOnlinePlayers()
            repeat(16) { scheduler.tick() }
        }
        repository.polledNames.map { batch -> batch.map { it.value } } shouldBe
            listOf(listOf("First", "Second"), listOf("Third", "First"))
        deposited shouldContainExactly listOf("Third", "Third")
        repository.granted shouldContainExactly listOf(event.id)

        players.removeAt(2)
        players.removeAt(1)
        service.pollOnlinePlayers()
        scheduler.tick(3)
        repository.polledNames.last().map { it.value } shouldBe listOf("First")
        players.clear()
        service.pollOnlinePlayers()
        repository.polledNames.size shouldBe 3
        players += player("Returned")
        service.pollOnlinePlayers()
        scheduler.tick(3)
        repository.polledNames.last().map { it.value } shouldBe listOf("Returned")
    }

    "standard and premium rewards use independent one-time claims" {
        val scheduler = TestTaskScheduler()
        val player = player("Steve")
        val server = mockk<Server>()
        every { server.onlinePlayers } returns mutableListOf(player)
        val event = voteEvent()
        val repository = RecordingRepository(pending = listOf(event))
        val ledger = RecordingLedger()
        val deposited = mutableListOf<String>()
        val service = service(server, scheduler, repository, ledger, VoteRewardDepositor { _, component ->
            deposited += component.key
            RewardDepositResult.APPLIED
        })

        service.deliverPending(player)
        repeat(16) { scheduler.tick() }

        deposited shouldContainExactly listOf("standard", "premium")
        ledger.claimed.map { it.identity.useId }.distinct().size shouldBe 2
        ledger.committed.size shouldBe 2
        repository.granted shouldContainExactly listOf(event.id)
    }

    "a refused token deposit retries without paying the committed Vault reward again" {
        val scheduler = TestTaskScheduler()
        val player = player("Steve")
        val server = mockk<Server>()
        every { server.onlinePlayers } returns mutableListOf(player)
        val event = voteEvent()
        val reward = requireNotNull(event.reward)
        val standard = event.oneTimeUseIdentity(requireNotNull(reward.component("standard")))
        val premium = event.oneTimeUseIdentity(requireNotNull(reward.component("premium")))
        val repository = RecordingRepository(pending = listOf(event))
        val ledger = RecordingLedger()
        val deposited = mutableListOf<VoteRewardComponent>()
        var premiumAvailable = false
        val service = service(server, scheduler, repository, ledger, VoteRewardDepositor { _, component ->
            if (component.key == "premium" && !premiumAvailable) {
                RewardDepositResult.REJECTED
            } else {
                deposited += component
                RewardDepositResult.APPLIED
            }
        })

        service.deliverPending(player)
        scheduler.tick(16)

        deposited shouldContainExactly listOf(reward.component("standard"))
        ledger.committed.map { it.identity } shouldContainExactly listOf(standard)
        ledger.released.map { it.identity } shouldContainExactly listOf(premium)
        repository.granted shouldBe emptyList()
        repository.recoveries shouldBe emptyList()

        premiumAvailable = true
        service.deliverPending(player)
        scheduler.tick(16)

        deposited shouldContainExactly reward.components
        ledger.committed.map { it.identity } shouldContainExactly listOf(standard, premium)
        repository.granted shouldContainExactly listOf(event.id)
    }

    "a lost acknowledgement after a deposit retains the claim for recovery" {
        val scheduler = TestTaskScheduler()
        val player = player("Steve")
        val server = mockk<Server>()
        every { server.onlinePlayers } returns mutableListOf(player)
        val event = voteEvent()
        val repository = RecordingRepository(pending = listOf(event))
        val ledger = RecordingLedger(failCommit = true)
        val deposited = mutableListOf<String>()
        val service = service(server, scheduler, repository, ledger, VoteRewardDepositor { _, component ->
            deposited += component.key
            RewardDepositResult.APPLIED
        })

        service.deliverPending(player)
        scheduler.tick(16)

        deposited shouldContainExactly listOf("standard")
        val claim = ledger.claimed.single()
        ledger.abandoned.single().identity shouldBe claim.identity
        ledger.released shouldBe emptyList()
        ledger.committed shouldBe emptyList()
        repository.recoveries shouldContainExactly listOf(Triple(event.id, player.uniqueId, "commit_unknown"))
        repository.granted shouldBe emptyList()
    }

    "granted reward keeps the monitoring brand color in the player message" {
        val scheduler = TestTaskScheduler()
        val player = player("Steve")
        val server = mockk<Server>()
        every { server.onlinePlayers } returns mutableListOf(player)
        val event = voteEvent(source = MonitoringSource.HOTMC)
        val repository = RecordingRepository(pending = listOf(event), markGrantedResult = true)
        val messages = mutableListOf<Component>()
        every { player.sendMessage(any<Component>()) } answers { messages += firstArg<Component>() }
        val root = java.nio.file.Files.createTempDirectory("arcvotes-reward-message")
        val fileSettings = ArcVotesSettings.load(root) { null }
        val locale = VoteLocale(root, { fileSettings.defaultLocale }, { fileSettings.useClientLocale })
        val service = service(server, scheduler, repository, RecordingLedger(), VoteRewardDepositor { _, _ ->
            RewardDepositResult.APPLIED
        }, locale)

        service.deliverPending(player)
        repeat(16) { scheduler.tick() }

        val plain = PlainTextComponentSerializer.plainText()
        messages.flatMap(Component::descendantsAndSelf).any { component ->
            component.color()?.value() == 0xFF5F56 && plain.serialize(component).contains("HotMC")
        } shouldBe true
        val rendered = messages.joinToString("\n") { plain.serialize(it) }
        rendered.contains("+1000💰 +3") shouldBe true
        rendered.contains("· +3") shouldBe false
    }

    "an in-flight event finishes with the generation captured before reload" {
        val scheduler = TestTaskScheduler()
        val player = player("Steve")
        val server = mockk<Server>()
        every { server.onlinePlayers } returns mutableListOf(player)
        val event = voteEvent()
        val repository = RecordingRepository(pending = listOf(event))
        val ledger = DelayedFirstClaimLedger()
        val oldDeposits = mutableListOf<String>()
        val newDeposits = mutableListOf<String>()
        val settings = testSettings()
        val locale = mockk<VoteLocale>(relaxed = true)
        val live = VoteLiveState(
            VoteLiveConfiguration(
                settings = settings,
                locale = locale,
                dailyStatus = null,
                ingress = null,
                rewardDepositor = VoteRewardDepositor { _, component ->
                    oldDeposits += component.key
                    RewardDepositResult.APPLIED
                },
                vaultReady = true,
                redisEconomyReady = true,
            ),
        )
        val service = VoteRewardService(
            server = server,
            tasks = LifecycleTaskScope(scheduler),
            repository = repository,
            ledger = ledger,
            live = live::current,
            logger = Logger.getAnonymousLogger().apply { level = Level.OFF },
            nativeWork = BudgetedTaskQueue(LifecycleTaskScope(scheduler)),
            pollTasks = LifecycleTaskScope(scheduler),
        )

        service.deliverPending(player)
        scheduler.tick(3)
        ledger.claimed.size shouldBe 1
        live.publish(
            live.current().copy(
                rewardDepositor = VoteRewardDepositor { _, component ->
                    newDeposits += component.key
                    RewardDepositResult.APPLIED
                },
            ),
        )
        ledger.completeFirst()
        repeat(16) { scheduler.tick() }

        oldDeposits shouldContainExactly listOf("standard", "premium")
        newDeposits shouldBe emptyList()
        repository.granted shouldContainExactly listOf(event.id)
    }

    "a claim recovered after restart on the same backend is quarantined instead of repeated" {
        val scheduler = TestTaskScheduler()
        val player = player("Steve")
        val server = mockk<Server>()
        every { server.onlinePlayers } returns mutableListOf(player)
        val event = voteEvent()
        val repository = RecordingRepository(pending = listOf(event))
        val requests = mutableListOf<OneTimeUseClaimRequest>()
        val ledger = object : OneTimeUseLedger {
            override fun claim(request: OneTimeUseClaimRequest): CompletableFuture<OneTimeUseClaimResult> {
                requests += request
                val result = if (request.scope == OneTimeUseScope.parse("spawn")) {
                    OneTimeUseClaimResult.Acquired(OneTimeUseClaim.acquired(request, newlyCreated = false))
                } else {
                    OneTimeUseClaimResult.Busy
                }
                return CompletableFuture.completedFuture(result)
            }

            override fun abandon(claim: OneTimeUseClaim): CompletableFuture<OneTimeUseAbandonResult> =
                CompletableFuture.completedFuture(OneTimeUseAbandonResult.RETAINED_FOR_RECOVERY)

            override fun commit(claim: OneTimeUseClaim): CompletableFuture<OneTimeUseCommitResult> =
                CompletableFuture.failedFuture(AssertionError("recovered claim must not be committed"))

            override fun release(claim: OneTimeUseClaim): CompletableFuture<OneTimeUseReleaseResult> =
                CompletableFuture.failedFuture(AssertionError("recovered claim must not be released"))
        }
        val service = service(server, scheduler, repository, ledger, VoteRewardDepositor { _, _ ->
            throw AssertionError("recovered claim must not repeat the reward effect")
        })

        service.deliverPending(player)
        repeat(12) { scheduler.tick() }

        requests.single().scope shouldBe OneTimeUseScope.parse("spawn")
        repository.recoveries shouldContainExactly listOf(Triple(event.id, player.uniqueId, "claim_recovered"))
        repository.granted shouldBe emptyList()
    }
})

private fun service(
    server: Server,
    scheduler: TestTaskScheduler,
    repository: RecordingRepository,
    ledger: OneTimeUseLedger,
    depositor: VoteRewardDepositor,
    locale: VoteLocale = mockk(relaxed = true),
    nanoTime: () -> Long = System::nanoTime,
    maximumOnlinePlayerBatch: Int = 500,
    onConfirmed: (VoteEvent, UUID) -> Unit = { _, _ -> },
    nativeWork: BudgetedTaskQueue? = null,
): VoteRewardService {
    val settings = testSettings()
    every { settings.reward } returns rewardSettings().copy(maximumOnlinePlayerBatch = maximumOnlinePlayerBatch)
    val live = VoteLiveState(
        VoteLiveConfiguration(
            settings = settings,
            locale = locale,
            dailyStatus = null,
            ingress = null,
            rewardDepositor = depositor,
            vaultReady = true,
            redisEconomyReady = true,
        ),
    )
    return VoteRewardService(
        server = server,
        tasks = LifecycleTaskScope(scheduler),
        repository = repository,
        ledger = ledger,
        live = live::current,
        logger = Logger.getAnonymousLogger().apply { level = Level.OFF },
        nativeWork = nativeWork ?: BudgetedTaskQueue(LifecycleTaskScope(scheduler)),
        pollTasks = LifecycleTaskScope(scheduler),
        nanoTime = nanoTime,
        onConfirmedEvent = onConfirmed,
    )
}

private fun testSettings(): ArcVotesSettings {
    val settings = mockk<ArcVotesSettings>()
    every { settings.serverId } returns "spawn"
    every { settings.reward } returns rewardSettings()
    val root = java.nio.file.Files.createTempDirectory("arcvotes-reward-settings")
    every { settings.presentations } returns ArcVotesSettings.load(root) { null }.presentations
    return settings
}

private fun rewardSettings(): RewardSettings = RewardSettings(
    enabled = true,
    pollIntervalSeconds = 5,
    maximumPendingPerPlayer = 16,
    standard = RewardComponentSettings(true, "standard", RewardProvider.VAULT, BigDecimal("1000.00")),
    premium = RewardComponentSettings(true, "premium", RewardProvider.REDIS_ECONOMY, BigDecimal("3.00"), "tokens"),
)

private fun player(name: String): Player = mockk<Player>().also { player ->
    every { player.name } returns name
    every { player.uniqueId } returns UUID.nameUUIDFromBytes(name.toByteArray())
    every { player.isOnline } returns true
}

private fun voteEvent(
    playerName: String = "Steve",
    source: MonitoringSource = MonitoringSource.MINECRAFT_RATING,
): VoteEvent {
    val reward = VoteRewardBundle(
        listOf(
            VoteRewardComponent("standard", RewardProvider.VAULT, BigDecimal("1000.00")),
            VoteRewardComponent("premium", RewardProvider.REDIS_ECONOMY, BigDecimal("3.00"), "tokens"),
        ),
    )
    return VoteEvent(
        id = UUID.randomUUID(),
        vote = AuthenticatedVote(
            source,
            "vote:test",
            NetworkPlayerName.of(playerName),
            Instant.EPOCH,
        ),
        receivedAt = Instant.EPOCH,
        reward = reward,
        rewardState = RewardState.PENDING,
    )
}

private class RecordingRepository(
    private val pending: List<VoteEvent> = emptyList(),
    private val markGrantedResult: Boolean = false,
    var pollFailure: Boolean = false,
    var singleLookupFailure: Boolean = false,
) : VoteRepository {
    val polledNames = mutableListOf<Set<NetworkPlayerName>>()
    val granted = mutableListOf<UUID>()
    val recoveries = mutableListOf<Triple<UUID, UUID?, String>>()
    var singlePlayerLookups = 0

    override fun initialize(): CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)

    override fun record(vote: AuthenticatedVote, reward: VoteRewardBundle?): CompletableFuture<VoteRecordResult> =
        CompletableFuture.failedFuture(UnsupportedOperationException())

    override fun findPending(playerName: NetworkPlayerName, limit: Int): CompletableFuture<List<VoteEvent>> {
        if (singleLookupFailure) throw IllegalStateException("simulated synchronous join failure")
        singlePlayerLookups += 1
        return CompletableFuture.completedFuture(pending)
    }

    override fun findPendingForPlayers(
        playerNames: Set<NetworkPlayerName>,
        perPlayerLimit: Int,
    ): CompletableFuture<Map<String, List<VoteEvent>>> {
        if (pollFailure) throw IllegalStateException("simulated synchronous poll failure")
        polledNames += playerNames
        val requested = playerNames.mapTo(hashSetOf()) { it.value.lowercase(Locale.ROOT) }
        return CompletableFuture.completedFuture(
            pending
                .filter { it.vote.normalizedPlayerName in requested }
                .groupBy { it.vote.normalizedPlayerName },
        )
    }

    override fun markGranted(eventId: UUID, playerId: UUID): CompletableFuture<Boolean> {
        granted += eventId
        return CompletableFuture.completedFuture(markGrantedResult)
    }

    override fun markRecovery(eventId: UUID, playerId: UUID?, failureCode: String): CompletableFuture<Boolean> {
        recoveries += Triple(eventId, playerId, failureCode)
        return CompletableFuture.completedFuture(true)
    }
}

private fun Component.descendantsAndSelf(): List<Component> =
    listOf(this) + children().flatMap(Component::descendantsAndSelf)

private class RecordingLedger(
    private val failCommit: Boolean = false,
) : OneTimeUseLedger {
    val claimed = mutableListOf<OneTimeUseClaimRequest>()
    val committed = mutableListOf<OneTimeUseClaim>()
    val released = mutableListOf<OneTimeUseClaim>()
    val abandoned = mutableListOf<OneTimeUseClaim>()

    override fun claim(request: OneTimeUseClaimRequest): CompletableFuture<OneTimeUseClaimResult> {
        claimed += request
        val result = if (committed.any { it.identity == request.identity }) {
            OneTimeUseClaimResult.AlreadyConsumed
        } else {
            OneTimeUseClaimResult.Acquired(OneTimeUseClaim.acquired(request, newlyCreated = true))
        }
        return CompletableFuture.completedFuture(result)
    }

    override fun commit(claim: OneTimeUseClaim): CompletableFuture<OneTimeUseCommitResult> {
        if (failCommit) return CompletableFuture.failedFuture(IllegalStateException("commit acknowledgement lost"))
        committed += claim
        return CompletableFuture.completedFuture(OneTimeUseCommitResult.COMMITTED)
    }

    override fun release(claim: OneTimeUseClaim): CompletableFuture<OneTimeUseReleaseResult> {
        released += claim
        return CompletableFuture.completedFuture(OneTimeUseReleaseResult.RELEASED)
    }

    override fun abandon(claim: OneTimeUseClaim): CompletableFuture<OneTimeUseAbandonResult> {
        abandoned += claim
        return CompletableFuture.completedFuture(OneTimeUseAbandonResult.RETAINED_FOR_RECOVERY)
    }
}

private class DelayedFirstClaimLedger : OneTimeUseLedger {
    val claimed = mutableListOf<OneTimeUseClaimRequest>()
    private val first = CompletableFuture<OneTimeUseClaimResult>()

    override fun claim(request: OneTimeUseClaimRequest): CompletableFuture<OneTimeUseClaimResult> {
        claimed += request
        if (claimed.size == 1) return first
        return CompletableFuture.completedFuture(
            OneTimeUseClaimResult.Acquired(OneTimeUseClaim.acquired(request, newlyCreated = true)),
        )
    }

    fun completeFirst() {
        val request = claimed.single()
        first.complete(OneTimeUseClaimResult.Acquired(OneTimeUseClaim.acquired(request, newlyCreated = true)))
    }

    override fun commit(claim: OneTimeUseClaim): CompletableFuture<OneTimeUseCommitResult> =
        CompletableFuture.completedFuture(OneTimeUseCommitResult.COMMITTED)

    override fun release(claim: OneTimeUseClaim): CompletableFuture<OneTimeUseReleaseResult> =
        CompletableFuture.completedFuture(OneTimeUseReleaseResult.RELEASED)

    override fun abandon(claim: OneTimeUseClaim): CompletableFuture<OneTimeUseAbandonResult> =
        CompletableFuture.completedFuture(OneTimeUseAbandonResult.RETAINED_FOR_RECOVERY)
}
