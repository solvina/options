package cz.solvina.options.domain.features.regime

import cz.solvina.options.domain.features.alert.AlertLevel
import cz.solvina.options.domain.features.alert.AlertPort
import cz.solvina.options.domain.features.connection.status.ConnectionStatusPort
import cz.solvina.options.domain.features.universe.UniversePort
import cz.solvina.options.domain.models.Symbol
import cz.solvina.options.shared.scheduling.runScheduled
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

private val logger = KotlinLogging.logger {}

/**
 * Keeps the regime cache populated off the trading/scan path. Sequential fetches (the IBKR
 * historical rate limiter paces them); a full pass over ~110 symbols takes 1–2 minutes.
 *
 *  - startup: reload the persisted regimes from the DB (no IBKR needed), then refresh only stale ones;
 *  - daily 07:00: refresh every symbol (new bar → new regime);
 *  - every 10 min: if any symbol is stale and IBKR is connected, refresh just those — at most once per
 *    [RegimeConfig.retryMinGapMinutes]. This is what re-initialises after an outage (2026-12-14: the
 *    07:00 run failed while Gateway was logged out and nothing retried for the rest of the day);
 *  - [requestRefresh]: manual trigger (REST), stale-only or all.
 *
 * A pass stops as soon as IBKR disconnects instead of timing out symbol by symbol.
 */
@Component
class RegimeWarmupService(
    private val regimeService: TrendRegimeService,
    private val universePort: UniversePort,
    private val connectionStatusPort: ConnectionStatusPort,
    private val alertPort: AlertPort,
    private val config: RegimeConfig,
    private val clock: Clock,
) {
    private val running = AtomicBoolean(false)
    private val lastAttempt = AtomicReference<Instant?>(null)
    private val lastResult = AtomicReference<String?>(null)
    private val staleAlerted = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Reload persisted regimes so a restart is fresh immediately, without IBKR. */
    @EventListener(ApplicationReadyEvent::class)
    fun loadPersisted() {
        runCatching { runBlocking { regimeService.loadFromStore() } }
            .onSuccess { logger.info { "[REGIME] loaded $it persisted regime(s) from DB" } }
            .onFailure { logger.warn { "[REGIME] could not load persisted regimes: ${it.message}" } }
    }

    /** One-shot after startup (delayed so the IV-rank warmup finishes first): only what's still stale. */
    @Scheduled(initialDelay = 600_000, fixedDelay = Long.MAX_VALUE, scheduler = "backgroundTaskScheduler")
    fun warmAtStartup() = runScheduled("Regime warmup (startup)") { warm(all = false, reason = "startup") }

    /** Daily pre-market refresh of every symbol. */
    @Scheduled(cron = "0 0 7 * * *", scheduler = "backgroundTaskScheduler")
    fun warmDaily() = runScheduled("Regime warmup (daily)", expectedPeriod = 24.hours) { warm(all = true, reason = "daily") }

    /** Freshness check: re-initialise stale symbols after an outage; alert while many are stale. */
    @Scheduled(initialDelay = 900_000, fixedDelay = 600_000, scheduler = "backgroundTaskScheduler")
    fun freshnessCheck() =
        runScheduled("Regime freshness check", timeout = 15.minutes) {
            val stale = regimeService.staleSymbols(universePort.getWatchlist())
            alertOnStale(stale)
            if (stale.isEmpty() || !connectionStatusPort.isConnected()) return@runScheduled
            val last = lastAttempt.get()
            if (last != null &&
                Duration.between(last, Instant.now(clock)) < Duration.ofMinutes(config.retryMinGapMinutes)
            ) {
                return@runScheduled
            }
            warm(all = false, reason = "freshness check")
            alertOnStale(regimeService.staleSymbols(universePort.getWatchlist()))
        }

    /** Manual trigger; runs in the background. Returns false if a pass is already running. */
    fun requestRefresh(all: Boolean): Boolean {
        if (running.get()) return false
        scope.launch { warm(all = all, reason = if (all) "manual (all)" else "manual (stale)") }
        return true
    }

    fun status(): Status {
        val symbols = universePort.getWatchlist()
        val stale = regimeService.staleSymbols(symbols)
        return Status(
            total = symbols.size,
            fresh = symbols.size - stale.size,
            stale = stale.map { it.value },
            oldestComputedAt = regimeService.oldestComputedAt(symbols),
            running = running.get(),
            lastAttempt = lastAttempt.get(),
            lastResult = lastResult.get(),
        )
    }

    data class Status(
        val total: Int,
        val fresh: Int,
        val stale: List<String>,
        val oldestComputedAt: Instant?,
        val running: Boolean,
        val lastAttempt: Instant?,
        val lastResult: String?,
    )

    suspend fun warm(
        all: Boolean,
        reason: String,
    ) {
        if (!running.compareAndSet(false, true)) {
            logger.info { "[REGIME WARMUP] $reason skipped — a pass is already running" }
            return
        }
        try {
            lastAttempt.set(Instant.now(clock))
            val watchlist = universePort.getWatchlist()
            val symbols = if (all) watchlist else regimeService.staleSymbols(watchlist)
            if (symbols.isEmpty()) {
                lastResult.set("nothing stale")
                return
            }
            if (!connectionStatusPort.isConnected()) {
                logger.warn { "[REGIME WARMUP] $reason skipped — IBKR not connected (${symbols.size} to refresh)" }
                lastResult.set("skipped: IBKR not connected")
                return
            }
            logger.info { "[REGIME WARMUP] $reason: computing regimes for ${symbols.size} symbols" }
            var ok = 0
            var failed = 0
            for (symbol in symbols) {
                if (!connectionStatusPort.isConnected()) {
                    logger.warn {
                        "[REGIME WARMUP] IBKR disconnected — stopping ($ok ok, $failed failed, ${symbols.size - ok - failed} left)"
                    }
                    break
                }
                val r = regimeService.refresh(symbol)
                if (r == null) {
                    failed++
                } else {
                    ok++
                    logger.info {
                        "[REGIME] $symbol = ${r.regime} bias=${r.bias} rsi=${r.rsi} " +
                            "(close=${r.lastClose} smaFast=${r.smaFast} smaSlow=${r.smaSlow} asOf=${r.asOf})"
                    }
                }
            }
            val summary = "$reason: $ok ok, $failed failed of ${symbols.size}"
            lastResult.set(summary)
            logger.info { "[REGIME WARMUP] done — $summary" }
        } finally {
            running.set(false)
        }
    }

    private suspend fun alertOnStale(stale: List<Symbol>) {
        if (stale.size >= config.staleAlertThreshold) {
            if (staleAlerted.compareAndSet(false, true)) {
                alertPort.send(
                    AlertLevel.WARN,
                    "Trend data stale — entries paused",
                    "${stale.size} symbols have no fresh trend/RSI regime, so no new spreads open on them " +
                        "(exits keep running). Auto-refresh retries while IBKR is connected. " +
                        "e.g. ${stale.take(8).joinToString { it.value }}",
                )
            }
        } else if (stale.isEmpty() && staleAlerted.compareAndSet(true, false)) {
            alertPort.send(AlertLevel.INFO, "Trend data fresh again", "All symbols have a fresh regime; entries resume.")
        }
    }
}
