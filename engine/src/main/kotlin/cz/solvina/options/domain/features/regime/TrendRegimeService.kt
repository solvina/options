package cz.solvina.options.domain.features.regime

import cz.solvina.options.domain.features.bars.RsiCalculator
import cz.solvina.options.domain.models.Symbol
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.toList
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

private val logger = KotlinLogging.logger {}

/**
 * Classifies a symbol's directional bias from daily closes: trend (SMA-fast vs SMA-slow) plus
 * momentum (RSI), combined via [directionalBias].
 *
 * [regimeFor] is a cache read only — it never fetches, so it's safe on the trading/scan path.
 * [refresh] does the (rate-limited) price-history fetch and is driven off-path by
 * [RegimeWarmupService]; successful results are persisted via [RegimeStorePort] and reloaded at
 * startup, so a restart doesn't need IBKR to know today's regimes.
 *
 * Fail-CLOSED (2026-12-14): a failed refresh never overwrites the cache with a default. With gating
 * on, the scanner asks [freshBiasFor], which returns null for a missing or stale regime — and the
 * scanner then opens nothing on that symbol (exits are unaffected).
 */
@Service
class TrendRegimeService(
    private val priceHistoryPort: PriceHistoryPort,
    private val config: RegimeConfig,
    private val store: RegimeStorePort,
    private val clock: Clock,
) {
    private val cache = ConcurrentHashMap<String, RegimeSignal>()

    /** Latest cached regime (possibly stale), or an empty NEUTRAL placeholder. No fetch — never blocks. For display/logging. */
    fun regimeFor(symbol: Symbol): RegimeSignal = cache[symbol.value] ?: RegimeSignal(TrendRegime.NEUTRAL, null, null, null)

    /** Latest cached directional bias, fresh or not. For display/logging; gating must use [freshBiasFor]. */
    fun biasFor(symbol: Symbol): DirectionalBias = regimeFor(symbol).bias

    /** The bias if the cached regime is fresh, else null (missing or stale → no new entries). No fetch. */
    fun freshBiasFor(symbol: Symbol): DirectionalBias? = cache[symbol.value]?.takeIf { isFresh(it) }?.bias

    /** Whether the scanner should let the bias gate strategy selection (vs observe-only logging). */
    fun gatingEnabled(): Boolean = config.gatingEnabled

    /** Fresh = computed within [RegimeConfig.maxAgeHours] from a bar at most [RegimeConfig.maxBarAgeDays] old. */
    fun isFresh(signal: RegimeSignal): Boolean {
        val computedAt = signal.computedAt ?: return false
        val asOf = signal.asOf ?: return false
        val now = Instant.now(clock)
        val ageOk = Duration.between(computedAt, now) <= Duration.ofHours(config.maxAgeHours)
        val barOk = ChronoUnit.DAYS.between(asOf, LocalDate.now(clock)) <= config.maxBarAgeDays
        return ageOk && barOk
    }

    /** Symbols (of [symbols]) whose regime is missing or stale. */
    fun staleSymbols(symbols: List<Symbol>): List<Symbol> = symbols.filter { s -> cache[s.value]?.let { isFresh(it) } != true }

    /** Oldest computation time among [symbols]' cached regimes (null if none cached). */
    fun oldestComputedAt(symbols: List<Symbol>): Instant? = symbols.mapNotNull { cache[it.value]?.computedAt }.minOrNull()

    /** Load the last persisted regimes into the cache (startup). Returns how many were loaded. */
    suspend fun loadFromStore(): Int {
        val latest = store.loadLatest()
        latest.forEach { (symbol, signal) -> cache.merge(symbol, signal) { old, new -> newer(old, new) } }
        return latest.size
    }

    /**
     * Fetch price history, classify, cache and persist. Returns null on failure — the previous cached
     * regime is kept untouched (it ages into STALE rather than being replaced by a default).
     */
    suspend fun refresh(symbol: Symbol): RegimeSignal? {
        val signal =
            runCatching {
                val bars = priceHistoryPort.fetchDailyPriceBars(symbol, config.lookbackDays).toList().sortedBy { it.date }
                // Too little history is treated as NO data (a truncated fetch must not pass as a NEUTRAL read).
                require(bars.size >= config.smaSlow) { "only ${bars.size} daily bars, need ${config.smaSlow}" }
                classifyRegime(
                    bars.map { it.close },
                    config.smaFast,
                    config.smaSlow,
                    config.rsiPeriod,
                    config.rsiOverbought,
                    config.rsiOversold,
                ).copy(asOf = bars.last().date, computedAt = Instant.now(clock))
            }.getOrElse {
                logger.warn { "[$symbol] regime computation failed (kept previous, no default): ${it.message}" }
                return null
            }
        cache[symbol.value] = signal
        runCatching { store.save(symbol.value, signal) }
            .onFailure { logger.warn { "[$symbol] regime computed but not persisted: ${it.message}" } }
        return signal
    }

    private fun newer(
        a: RegimeSignal,
        b: RegimeSignal,
    ): RegimeSignal = if ((b.computedAt ?: Instant.MIN) > (a.computedAt ?: Instant.MIN)) b else a
}

/**
 * Pure classification from an oldest-first list of daily closes.
 * UPTREND: close > smaFast > smaSlow. DOWNTREND: close < smaFast < smaSlow. Else NEUTRAL.
 * Fewer than [slow] bars → NEUTRAL (fail-open). Also computes RSI([rsiPeriod]) and the resulting
 * [DirectionalBias]; RSI params are defaulted so trend-only callers/tests are unaffected.
 */
internal fun classifyRegime(
    closes: List<BigDecimal>,
    fast: Int,
    slow: Int,
    rsiPeriod: Int = 14,
    rsiOverbought: Double = 70.0,
    rsiOversold: Double = 30.0,
): RegimeSignal {
    if (closes.size < slow) return RegimeSignal(TrendRegime.NEUTRAL, closes.lastOrNull(), null, null)
    val last = closes.last()
    val smaFast = closes.takeLast(fast).average()
    val smaSlow = closes.takeLast(slow).average()
    val regime =
        when {
            last > smaFast && smaFast > smaSlow -> TrendRegime.UPTREND
            last < smaFast && smaFast < smaSlow -> TrendRegime.DOWNTREND
            else -> TrendRegime.NEUTRAL
        }
    val rsi = computeRsi(closes, rsiPeriod)
    val bias =
        directionalBias(
            regime,
            rsi,
            rsiOverbought,
            rsiOversold,
            belowBothAverages = last < smaFast && last < smaSlow,
            aboveBothAverages = last > smaFast && last > smaSlow,
        )
    val change10d =
        closes.getOrNull(closes.size - 11)?.takeIf { it.signum() > 0 }?.let {
            (last.toDouble() / it.toDouble() - 1.0) * 100.0
        }
    return RegimeSignal(regime, last, smaFast, smaSlow, rsi, bias, change10d)
}

/**
 * Wilder's RSI over an oldest-first close series, scaled to 2dp. Returns null with fewer than
 * [period]+1 bars. Delegates to [RsiCalculator] — the single RSI implementation, shared with the
 * stock strategies, so a regime read and a backtest can never disagree about the same series.
 */
internal fun computeRsi(
    closes: List<BigDecimal>,
    period: Int,
): BigDecimal? {
    if (period < 1 || closes.size < period + 1) return null
    val rsi = RsiCalculator.last(closes.map { it.toDouble() }, period) ?: return null
    return BigDecimal(rsi).setScale(2, RoundingMode.HALF_UP)
}

private fun List<BigDecimal>.average(): BigDecimal =
    if (isEmpty()) BigDecimal.ZERO else reduce(BigDecimal::add).divide(BigDecimal(size), 4, RoundingMode.HALF_UP)
