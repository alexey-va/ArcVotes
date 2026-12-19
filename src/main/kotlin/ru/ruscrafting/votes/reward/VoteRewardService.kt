package ru.ruscrafting.votes.reward

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import org.bukkit.Server
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.BudgetedTaskQueue
import java.util.concurrent.CompletableFuture
import ru.arc.network.NetworkPlayerName
import ru.arc.observability.StructuredDebugLine
import ru.arc.onetime.OneTimeUseAbandonResult
import ru.arc.onetime.OneTimeUseClaim
import ru.arc.onetime.OneTimeUseClaimRequest
import ru.arc.onetime.OneTimeUseClaimResult
import ru.arc.onetime.OneTimeUseCommitResult
import ru.arc.onetime.OneTimeUseLedger
import ru.arc.onetime.OneTimeUseReleaseResult
import ru.arc.onetime.OneTimeUseScope
import ru.arc.paper.api.ArcTelemetryProvider
import ru.ruscrafting.votes.domain.RewardState
import ru.ruscrafting.votes.domain.VoteEvent
import ru.ruscrafting.votes.domain.VoteRewardComponent
import ru.ruscrafting.votes.live.VoteLiveConfiguration
import ru.ruscrafting.votes.storage.VoteRepository
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Owns online vote reward reconciliation for one Paper runtime.
 *
 * Bukkit player discovery and provider mutations stay on the primary thread;
 * repository and ledger calls complete asynchronously. One periodic query is
 * bounded to currently online names, and per-player execution is serialized.
 */
class VoteRewardService(
    private val server: Server,
    private val tasks: LifecycleTaskScope,
    private val repository: VoteRepository,
    private val ledger: OneTimeUseLedger,
    private val live: () -> VoteLiveConfiguration,
    private val logger: Logger,
    private val nativeWork: BudgetedTaskQueue,
    private val pollTasks: LifecycleTaskScope = LifecycleTaskScope(),
    private val nanoTime: () -> Long = System::nanoTime,
    private val onConfirmedEvent: (VoteEvent, UUID) -> Unit = { _, _ -> },
) : Listener, AutoCloseable {
    private val closed = AtomicBoolean()
    private val activePlayers = ConcurrentHashMap.newKeySet<UUID>()
    private val pollInFlight = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val nextPollAtNanos = AtomicLong(0L)
    private var nextPlayerOffset = 0
    private val scope = OneTimeUseScope.parse(live().settings.serverId)
    private val debug = StructuredDebugLine("ARCVOTES_REWARD")

    internal val delivering: Int get() = activePlayers.size
    internal val polling: Boolean get() = pollInFlight.get()

    fun start() {
        check(started.compareAndSet(false, true)) { "Vote reward service is already started" }
        schedulePolling()
        pollTick()
    }

    /** Applies a new interval without replacing the timer or invalidating in-flight callbacks. */
    fun reconfigurePolling() {
        check(started.get()) { "Vote reward service is not started" }
        nextPollAtNanos.set(0L)
    }

    override fun close() {
        closed.set(true)
        pollTasks.close()
    }

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) {
        deliverPending(event.player)
    }

    fun onDurableEvent(event: VoteEvent) {
        val runtime = live()
        runtime.dailyStatus?.observe(event)
        if (event.rewardState != RewardState.PENDING) return
        if (!runtime.settings.reward.enabled) return
        nativeWork.call({ !closed.get() }) {
            server.getPlayerExact(event.vote.playerName.value)?.takeIf(Player::isOnline)?.let(::deliverPending)
        }
    }

    internal fun pollOnlinePlayers() {
        val runtime = live()
        val reward = runtime.settings.reward
        if (closed.get() || !reward.enabled || !pollInFlight.compareAndSet(false, true)) return
        // This is a reference snapshot only; all per-player native getters run in shared-budget steps.
        val players = server.onlinePlayers.toTypedArray()
        if (players.isEmpty()) {
            nextPlayerOffset = 0
            pollInFlight.set(false)
            return
        }
        val start = nextPlayerOffset % players.size
        val batchSize = minOf(reward.maximumOnlinePlayerBatch, players.size)
        val online = linkedMapOf<String, Player>()
        val names = linkedSetOf<NetworkPlayerName>()
        var offset = 0
        nativeWork.submit({ !closed.get() }) {
            if (offset >= batchSize) true else {
                val player = players[(start + offset++) % players.size]
                if (player.isOnline) {
                    val name = player.name
                    online[name.lowercase(Locale.ROOT)] = player
                    names += NetworkPlayerName.of(name)
                }
                false
            }
        }.whenComplete { _, captureFailure ->
            if (captureFailure != null) { pollInFlight.set(false); return@whenComplete }
            nextPlayerOffset = (start + batchSize) % players.size
            val lookup = try {
                repository.findPendingForPlayers(names, reward.maximumPendingPerPlayer)
            } catch (failure: Throwable) {
                pollInFlight.set(false)
                logger.log(Level.WARNING, "Could not start pending vote reward poll", failure)
                return@whenComplete
            }
            lookup.whenCompletePaper(onRejected = { pollInFlight.set(false) }) { pending, failure ->
                if (failure != null) {
                    pollInFlight.set(false)
                    logger.log(Level.WARNING, "Could not poll pending vote rewards", failure)
                } else {
                    val deliveries = pending.orEmpty().entries.iterator()
                    nativeWork.submit({ !closed.get() }) {
                        if (!deliveries.hasNext()) true else {
                            val (normalizedName, events) = deliveries.next()
                            online[normalizedName]?.let { player -> deliverLoaded(player, events) }
                            false
                        }
                    }.whenComplete { _, _ -> pollInFlight.set(false) }
                }
            }
        }
    }

    fun deliverPending(player: Player) {
        val reward = live().settings.reward
        if (closed.get() || !reward.enabled || !activePlayers.add(player.uniqueId)) return
        val lookup = try {
            repository.findPending(NetworkPlayerName.of(player.name), reward.maximumPendingPerPlayer)
        } catch (failure: Throwable) {
            activePlayers.remove(player.uniqueId)
            logger.log(Level.WARNING, "Could not start loading pending vote rewards", failure)
            return
        }
        lookup
            .whenCompletePaper(player.uniqueId) { events, failure ->
                if (failure != null) {
                    logger.log(Level.WARNING, "Could not load pending vote rewards", failure)
                    finish(player.uniqueId)
                } else {
                    deliverNextEvent(player, events.orEmpty(), 0)
                }
            }
    }

    private fun deliverLoaded(player: Player, events: List<VoteEvent>) {
        if (events.isEmpty() || !activePlayers.add(player.uniqueId)) return
        deliverNextEvent(player, events, 0)
    }

    private fun deliverNextEvent(player: Player, events: List<VoteEvent>, eventIndex: Int) {
        if (closed.get() || eventIndex >= events.size || !player.isOnline) {
            finish(player.uniqueId)
            return
        }
        val runtime = live()
        if (!runtime.settings.reward.enabled) {
            finish(player.uniqueId)
            return
        }
        val event = events[eventIndex]
        runCatching { onConfirmedEvent(event, player.uniqueId) }
            .onFailure { failure -> logger.log(Level.WARNING, "Could not publish confirmed vote", failure) }
        runtime.dailyStatus?.observe(event)
        val components = requireNotNull(event.reward) { "Pending vote has no reward bundle" }.components
        deliverComponent(
            player, event, components, componentIndex = 0, anyApplied = false, events, eventIndex, runtime,
            onCompleted = { ArcProductTelemetryBridge.rewardClaimed(player.uniqueId, "vote:${event.id}") },
        )
    }

    private fun deliverComponent(
        player: Player,
        event: VoteEvent,
        components: List<VoteRewardComponent>,
        componentIndex: Int,
        anyApplied: Boolean,
        events: List<VoteEvent>,
        eventIndex: Int,
        runtime: VoteLiveConfiguration,
        onCompleted: (() -> Unit)? = null,
    ) {
        if (componentIndex >= components.size) {
            markGranted(player, event, notify = anyApplied, events, eventIndex, runtime, onCompleted)
            return
        }
        if (!player.isOnline) {
            deliverNextEvent(player, events, events.size)
            return
        }
        val component = components[componentIndex]
        val identity = event.oneTimeUseIdentity(component)
        val request = OneTimeUseClaimRequest(
            identity = identity,
            claimId = identity.useId,
            claimantId = player.uniqueId,
            scope = scope,
        )
        ledger.claim(request).whenCompletePaper(player.uniqueId) { result, failure ->
            if (failure != null) {
                logger.log(
                    Level.WARNING,
                    debug.line("source" to event.vote.source.configKey, "component" to component.key, "outcome" to "claim_unknown"),
                    failure,
                )
                deliverNextEvent(player, events, eventIndex + 1)
                return@whenCompletePaper
            }
            when (result) {
                is OneTimeUseClaimResult.Acquired -> {
                    if (result.claim.newlyCreated) {
                        applyComponent(
                            player,
                            event,
                            components,
                            componentIndex,
                            anyApplied,
                            result.claim,
                            events,
                            eventIndex,
                            runtime,
                            onCompleted,
                        )
                    } else {
                        abandonForRecovery(
                            player,
                            event,
                            component,
                            result.claim,
                            "claim_recovered",
                            events,
                            eventIndex,
                        )
                    }
                }
                OneTimeUseClaimResult.AlreadyConsumed ->
                    deliverComponent(
                        player,
                        event,
                        components,
                        componentIndex + 1,
                        anyApplied,
                        events,
                        eventIndex,
                        runtime,
                        onCompleted,
                    )
                OneTimeUseClaimResult.Busy -> deliverNextEvent(player, events, eventIndex + 1)
                OneTimeUseClaimResult.IdentityConflict,
                OneTimeUseClaimResult.Missing,
                -> markRecovery(player, event, component, "claim_conflict", events, eventIndex)
                null -> markRecovery(player, event, component, "claim_missing_result", events, eventIndex)
            }
        }
    }

    private fun applyComponent(
        player: Player,
        event: VoteEvent,
        components: List<VoteRewardComponent>,
        componentIndex: Int,
        anyApplied: Boolean,
        claim: OneTimeUseClaim,
        events: List<VoteEvent>,
        eventIndex: Int,
        runtime: VoteLiveConfiguration,
        onCompleted: (() -> Unit)? = null,
    ) {
        val component = components[componentIndex]
        if (!player.isOnline) {
            releaseAndContinue(player, event, component, claim, events, eventIndex)
            return
        }
        val auditToken =
            ArcAuditRewardBridge.mark(
                player.uniqueId,
                component,
                event.oneTimeUseIdentity(component).useId.toString(),
            )
        val result = try {
            requireNotNull(runtime.rewardDepositor) { "Vote reward provider is unavailable" }.deposit(player, component)
        } catch (failure: Throwable) {
            ArcAuditRewardBridge.cancel(player.uniqueId, auditToken)
            logger.log(
                Level.SEVERE,
                debug.line("source" to event.vote.source.configKey, "component" to component.key, "outcome" to "effect_unknown"),
                failure,
            )
            abandonForRecovery(player, event, component, claim, "effect_unknown", events, eventIndex)
            return
        }
        if (result != RewardDepositResult.APPLIED) {
            ArcAuditRewardBridge.cancel(player.uniqueId, auditToken)
            logger.warning(
                debug.line("source" to event.vote.source.configKey, "component" to component.key, "outcome" to "provider_rejected"),
            )
            releaseAndContinue(player, event, component, claim, events, eventIndex)
            return
        }
        ledger.commit(claim).whenCompletePaper(player.uniqueId) { committed, failure ->
            if (failure != null || committed !in setOf(OneTimeUseCommitResult.COMMITTED, OneTimeUseCommitResult.ALREADY_COMMITTED)) {
                logger.log(
                    Level.SEVERE,
                    debug.line("source" to event.vote.source.configKey, "component" to component.key, "outcome" to "commit_unknown"),
                    failure,
                )
                abandonForRecovery(player, event, component, claim, "commit_unknown", events, eventIndex)
            } else {
                deliverComponent(
                    player,
                    event,
                    components,
                    componentIndex + 1,
                    anyApplied = true,
                    events,
                    eventIndex,
                    runtime,
                    onCompleted,
                )
            }
        }
    }

    private fun releaseAndContinue(
        player: Player,
        event: VoteEvent,
        component: VoteRewardComponent,
        claim: OneTimeUseClaim,
        events: List<VoteEvent>,
        eventIndex: Int,
    ) {
        ledger.release(claim).whenCompletePaper(player.uniqueId) { released, failure ->
            if (failure == null && released in setOf(OneTimeUseReleaseResult.RELEASED, OneTimeUseReleaseResult.ALREADY_RELEASED)) {
                deliverNextEvent(player, events, eventIndex + 1)
            } else {
                markRecovery(player, event, component, "release_unknown", events, eventIndex)
            }
        }
    }

    private fun abandonForRecovery(
        player: Player,
        event: VoteEvent,
        component: VoteRewardComponent,
        claim: OneTimeUseClaim,
        failureCode: String,
        events: List<VoteEvent>,
        eventIndex: Int,
    ) {
        ledger.abandon(claim).whenCompletePaper(player.uniqueId) { abandoned, failure ->
            if (failure == null && abandoned == OneTimeUseAbandonResult.ALREADY_COMMITTED) {
                deliverNextEvent(player, events, eventIndex + 1)
            } else {
                markRecovery(player, event, component, failureCode, events, eventIndex)
            }
        }
    }

    private fun markGranted(
        player: Player,
        event: VoteEvent,
        notify: Boolean,
        events: List<VoteEvent>,
        eventIndex: Int,
        runtime: VoteLiveConfiguration,
        onCompleted: (() -> Unit)? = null,
    ) {
        repository.markGranted(event.id, player.uniqueId).whenCompletePaper(player.uniqueId) { updated, failure ->
            if (failure != null) {
                logger.log(Level.SEVERE, debug.line("source" to event.vote.source.configKey, "outcome" to "state_unknown"), failure)
            } else if (updated == true) {
                onCompleted?.invoke()
                if (notify && player.isOnline) {
                    runCatching { sendRewardMessage(player, event, runtime) }
                        .onFailure { displayFailure -> logger.log(Level.WARNING, "Vote reward was granted but its message could not be shown", displayFailure) }
                }
            }
            deliverNextEvent(player, events, eventIndex + 1)
        }
    }

    private fun sendRewardMessage(player: Player, event: VoteEvent, runtime: VoteLiveConfiguration) {
        val presentation = runtime.settings.presentations.getValue(event.vote.source)
        val rewardComponents = requireNotNull(event.reward).components.map { component ->
            runtime.locale.render(
                "reward.component-${component.key}",
                player,
                mapOf("amount" to runtime.locale.text(component.amount.stripTrailingZeros().toPlainString())),
            )
        }
        val rewards = Component.join(
            JoinConfiguration.separator(runtime.locale.render("reward.component-spacing", player)),
            rewardComponents,
        )
        runtime.locale.renderLines(
            "reward.granted",
            player,
            mapOf(
                "site" to runtime.locale.site(event.vote.source, player, presentation.displayName),
                "rewards" to rewards,
            ),
        ).forEach(player::sendMessage)
    }

    private fun markRecovery(
        player: Player,
        event: VoteEvent,
        component: VoteRewardComponent,
        failureCode: String,
        events: List<VoteEvent>,
        eventIndex: Int,
    ) {
        repository.markRecovery(event.id, player.uniqueId, failureCode).whenCompletePaper(player.uniqueId) { _, failure ->
            if (failure != null) logger.log(Level.SEVERE, "Could not retain vote reward for recovery", failure)
            logger.warning(
                debug.line(
                    "source" to event.vote.source.configKey,
                    "component" to component.key,
                    "outcome" to "recovery",
                    "code" to failureCode,
                ),
            )
            deliverNextEvent(player, events, eventIndex + 1)
        }
    }

    private fun <T> CompletableFuture<T>.whenCompletePaper(
        playerId: UUID? = null,
        onRejected: () -> Unit = {},
        callback: (T?, Throwable?) -> Unit,
    ) {
        whenComplete { value, failure ->
            nativeWork.call({ !closed.get() }) { callback(value, failure) }
                .whenComplete { _, schedulingFailure ->
                    if (schedulingFailure != null) {
                        playerId?.let(activePlayers::remove)
                        onRejected()
                        if (!closed.get()) logger.log(Level.WARNING, "Vote native continuation was rejected", schedulingFailure)
                    }
                }
        }
    }

    private fun finish(playerId: UUID) {
        activePlayers.remove(playerId)
    }

    private fun schedulePolling() {
        checkNotNull(pollTasks.runTimer(POLL_TICK_TICKS, POLL_TICK_TICKS, ::pollTick)) {
            "Vote reward poll scope is not active"
        }
    }

    private fun pollTick() {
        val now = nanoTime()
        while (true) {
            val current = nextPollAtNanos.get()
            if (current > now) return
            val interval = TimeUnit.SECONDS.toNanos(live().settings.reward.pollIntervalSeconds)
            if (nextPollAtNanos.compareAndSet(current, now + interval)) {
                pollOnlinePlayers()
                return
            }
        }
    }

    private companion object {
        const val TICKS_PER_SECOND = 20L
        const val POLL_TICK_TICKS = TICKS_PER_SECOND
    }
}

internal object ArcAuditRewardBridge {
    fun mark(playerId: UUID, component: VoteRewardComponent, rewardId: String): String? {
        return runCatching {
            if (!Bukkit.getPluginManager().isPluginEnabled("ARC")) return@runCatching null
            AvailableArcTelemetry.mark(
                playerId,
                component,
                rewardId,
            )
        }.getOrNull()
    }

    fun cancel(playerId: UUID, token: String?) {
        if (token == null) return
        runCatching {
            if (Bukkit.getPluginManager().isPluginEnabled("ARC")) {
                AvailableArcTelemetry.cancel(playerId, token)
            }
        }
    }

    private object AvailableArcTelemetry {
        fun mark(playerId: UUID, component: VoteRewardComponent, rewardId: String): String? =
            Bukkit.getServicesManager().load(ArcTelemetryProvider::class.java)?.markExternalReward(
                playerId,
                "voting",
                "vote_reward",
                component.amount.toDouble(),
                if (component.provider == ru.ruscrafting.votes.domain.RewardProvider.VAULT) "vault" else component.currencyId,
                rewardId,
            )

        fun cancel(playerId: UUID, token: String) {
            Bukkit.getServicesManager().load(ArcTelemetryProvider::class.java)?.cancelAudit(playerId, token)
        }
    }
}

internal object ArcProductTelemetryBridge {
    fun rewardClaimed(playerId: UUID, operationId: String): Boolean {
        return runCatching {
            Bukkit.getPluginManager().isPluginEnabled("ARC") &&
                AvailableArcTelemetry.rewardClaimed(playerId, operationId)
        }.getOrDefault(false)
    }

    private object AvailableArcTelemetry {
        fun rewardClaimed(playerId: UUID, operationId: String): Boolean =
            Bukkit.getServicesManager().load(ArcTelemetryProvider::class.java)
                ?.recordEvent(playerId, "arcvotes", "vote_reward_claimed", operationId) == true
    }
}
