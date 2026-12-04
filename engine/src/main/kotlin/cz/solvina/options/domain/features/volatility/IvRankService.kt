package cz.solvina.options.domain.features.volatility

import cz.solvina.options.domain.features.scanner.ScannerConfig
import cz.solvina.options.domain.models.IvRank
import cz.solvina.options.domain.models.Symbol
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

private val logger = KotlinLogging.logger {}

@Service
class IvRankService(
    private val histDataPort: HistoricalDataPort,
    private val config: ScannerConfig,
    private val clock: Clock,
    private val store: IvRankStorePort,
    private val scope: CoroutineScope,
) : VolatilityPort {
    private data class CachedIvRank(
        val ivRank: IvRank,
        val cachedAt: Instant,
    )

    private val cache = ConcurrentHashMap<Symbol, CachedIvRank>()

    // Symbols with a background refresh in flight, so we don't queue duplicates while serving stale.
    private val refreshing = ConcurrentHashMap.newKeySet<Symbol>()

    // Daily IV series per symbol (oldest first), persisted with the rank since v51. A refresh asks IBKR
    // only for the days after the last stored bar. 2026-12-04: re-fetching 365 days for every symbol on
    // every hourly refresh and every warmup made IB Gateway hold ~850 MB of heap and stall (12-01, 12-03).
    private val histories = ConcurrentHashMap<Symbol, List<IvPoint>>()

    // Full-year fetches (first fill of a symbol) run one at a time so the one-off backfill trickles in.
    private val fullFetchPermit = Semaphore(1)

    /** Warm the in-memory cache from the persistent store so the first scan after a restart does not
     *  re-fetch IV history for every symbol at once (which bursts IBKR historical pacing). */
    @EventListener(ApplicationReadyEvent::class)
    fun warmCache() {
        val loaded = store.loadAll()
        loaded.forEach { (symbol, v) ->
            cache[symbol] = CachedIvRank(IvRank(rank = v.rank, currentIv = v.currentIv, calculatedAt = v.calculatedAt), v.calculatedAt)
            if (v.history.isNotEmpty()) histories[symbol] = v.history
        }
        if (loaded.isNotEmpty()) logger.info { "IV-rank cache warm-loaded ${loaded.size} symbols from store" }
    }

    override suspend fun getIvRank(symbol: Symbol): IvRank {
        val now = Instant.now(clock)
        val cached = cache[symbol]
        val ttl = Duration.ofMinutes(config.ivCacheTtlMinutes)
        if (cached != null && now.isBefore(cached.cachedAt.plus(ttl))) {
            logger.debug { "[$symbol] IV Rank cache hit: ${cached.ivRank.rank}" }
            return cached.ivRank
        }

        // Serve-stale-while-revalidate: within the stale window, return the persisted/old value and
        // refresh in the background (paced by the rate limiter) instead of blocking the scan — and
        // instead of every symbol re-fetching synchronously at once after a restart.
        val staleWindow = Duration.ofHours(config.ivServeStaleHours)
        if (cached != null && now.isBefore(cached.cachedAt.plus(staleWindow))) {
            triggerBackgroundRefresh(symbol)
            logger.debug { "[$symbol] IV Rank serving stale (${cached.ivRank.rank}) — refresh queued" }
            return cached.ivRank
        }

        return computeAndCache(symbol)
    }

    private fun triggerBackgroundRefresh(symbol: Symbol) {
        if (!refreshing.add(symbol)) return
        scope.launch {
            try {
                computeAndCache(symbol)
            } catch (e: Exception) {
                logger.warn { "[$symbol] IV-rank background refresh failed: ${e.message}" }
            } finally {
                refreshing.remove(symbol)
            }
        }
    }

    private suspend fun computeAndCache(symbol: Symbol): IvRank {
        val today = LocalDate.now(clock)
        val windowStart = today.minusDays(config.ivHistoryDays.toLong())
        val known = histories[symbol].orEmpty().filter { !it.date.isBefore(windowStart) }
        val fetched =
            if (known.isEmpty()) {
                fullFetchPermit.withPermit { fetchIv(symbol, config.ivHistoryDays) }
            } else {
                // Days since the last stored bar, plus a day of overlap (the last bar may have been an
                // intraday value). Calendar days, as IBKR's "N D" duration is.
                val days = (ChronoUnit.DAYS.between(known.last().date, today) + 2).toInt().coerceIn(2, config.ivHistoryDays)
                logger.debug { "[$symbol] IV history incremental: $days day(s) after ${known.last().date}" }
                fetchIv(symbol, days)
            }
        val series =
            (known.associateBy { it.date } + fetched.associateBy { it.date })
                .values
                .filter { !it.date.isBefore(windowStart) }
                .sortedBy { it.date }
        check(series.isNotEmpty()) { "No IV data for $symbol over ${config.ivHistoryDays} days" }
        histories[symbol] = series

        val currentIv = series.last().iv
        val ivMin = series.minOf { it.iv }
        val ivMax = series.maxOf { it.iv }

        val rank =
            if (ivMax == ivMin) {
                50.0
            } else {
                (currentIv - ivMin) / (ivMax - ivMin) * 100.0
            }

        val now = Instant.now(clock)
        val ivRank = IvRank(rank = rank, currentIv = currentIv, calculatedAt = now)
        cache[symbol] = CachedIvRank(ivRank, now)
        val ivs = series.map { it.iv }
        val summary =
            IvSummary(
                min = ivMin,
                max = ivMax,
                percentile = ivs.count { it < currentIv } * 100.0 / ivs.size,
                sampleDays = ivs.size,
                recent = ivs.takeLast(RECENT_IV_DAYS),
            )
        runCatching {
            store.save(symbol, StoredIvRank(rank = rank, currentIv = currentIv, calculatedAt = now, summary = summary, history = series))
        }.onFailure { logger.warn { "[$symbol] Failed to persist IV rank: ${it.message}" } }
        logger.info {
            "[$symbol] IV Rank: ${"%.1f".format(
                rank,
            )}% (iv=${"%.4f".format(currentIv)}, min=${"%.4f".format(ivMin)}, max=${"%.4f".format(ivMax)})"
        }
        return ivRank
    }

    private suspend fun fetchIv(
        symbol: Symbol,
        days: Int,
    ): List<IvPoint> =
        histDataPort
            .fetchDailyBars(symbol, days)
            .toList()
            .mapNotNull { bar -> bar.iv?.let { IvPoint(bar.date, it) } }

    private companion object {
        const val RECENT_IV_DAYS = 30
    }
}
