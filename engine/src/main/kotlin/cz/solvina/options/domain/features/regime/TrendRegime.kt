package cz.solvina.options.domain.features.regime

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

/** A symbol's trend regime — the directional backdrop for a spread strategy (bull/bear/neutral). */
enum class TrendRegime { UPTREND, DOWNTREND, NEUTRAL }

/** A strategy's directional bias (bull put = bullish, bear call = bearish). */
enum class DirectionalBias { BULLISH, BEARISH, NEUTRAL }

/** How a [TrendRegime] relates to a strategy's [DirectionalBias] — for observe-only logging. */
fun alignment(
    regime: TrendRegime,
    bias: DirectionalBias,
): String =
    when {
        regime == TrendRegime.NEUTRAL || bias == DirectionalBias.NEUTRAL -> "neutral"
        (bias == DirectionalBias.BULLISH && regime == TrendRegime.UPTREND) ||
            (bias == DirectionalBias.BEARISH && regime == TrendRegime.DOWNTREND) -> "aligned"
        else -> "OPPOSITE"
    }

/** Regime plus the inputs that produced it, for logging / future UI. */
data class RegimeSignal(
    val regime: TrendRegime,
    val lastClose: BigDecimal?,
    val smaFast: BigDecimal?,
    val smaSlow: BigDecimal?,
    /** RSI(period) on daily closes; null until enough history. */
    val rsi: BigDecimal? = null,
    /** Which strategy the combined signal favours (bull put = BULLISH, bear call = BEARISH). */
    val bias: DirectionalBias = DirectionalBias.NEUTRAL,
    /** Close-to-close change over the last 10 sessions, in percent; null with too little history. */
    val change10dPct: Double? = null,
    /** Date of the newest daily bar the signal was computed from; null = never computed. */
    val asOf: LocalDate? = null,
    /** When the signal was computed; null = never computed (a placeholder, always stale). */
    val computedAt: Instant? = null,
)

/**
 * Combine trend ([regime]) and momentum ([rsi]) into a strategy bias. Trend-following and
 * mean-reverting cover each other's blind spots:
 *  - UPTREND & not overbought        → BULLISH (sell the downside we don't expect → bull put)
 *  - DOWNTREND & not oversold        → BEARISH (sell the upside we don't expect → bear call)
 *  - NEUTRAL & oversold              → BULLISH (fade the drop → bull put)
 *  - NEUTRAL & overbought            → BEARISH (fade the rally → bear call)
 *  - stretched-with-trend / mid-RSI  → NEUTRAL (don't force a side)
 *
 * [rsi] null (insufficient history) falls back to trend only. Overbought = rsi ≥ [overbought];
 * oversold = rsi ≤ [oversold].
 *
 * Never fade a breakdown or a breakout (2026-11-23, UNH): oversold while the close is BELOW both
 * moving averages is a falling knife, not a dip → BEARISH (bear call only). Overbought while ABOVE
 * both → BULLISH (bull put only). Before this, UNH (close 334, SMA50 388, SMA200 369, RSI 28) read
 * NEUTRAL & oversold → BULLISH, because SMA50 had not yet crossed under SMA200.
 */
fun directionalBias(
    regime: TrendRegime,
    rsi: BigDecimal?,
    overbought: Double,
    oversold: Double,
    belowBothAverages: Boolean = false,
    aboveBothAverages: Boolean = false,
): DirectionalBias {
    if (rsi == null) {
        return when (regime) {
            TrendRegime.UPTREND -> DirectionalBias.BULLISH
            TrendRegime.DOWNTREND -> DirectionalBias.BEARISH
            TrendRegime.NEUTRAL -> DirectionalBias.NEUTRAL
        }
    }
    val overboughtHit = rsi >= BigDecimal(overbought)
    val oversoldHit = rsi <= BigDecimal(oversold)
    return when {
        oversoldHit && belowBothAverages -> DirectionalBias.BEARISH
        overboughtHit && aboveBothAverages -> DirectionalBias.BULLISH
        regime == TrendRegime.UPTREND && !overboughtHit -> DirectionalBias.BULLISH
        regime == TrendRegime.DOWNTREND && !oversoldHit -> DirectionalBias.BEARISH
        regime == TrendRegime.NEUTRAL && oversoldHit -> DirectionalBias.BULLISH
        regime == TrendRegime.NEUTRAL && overboughtHit -> DirectionalBias.BEARISH
        else -> DirectionalBias.NEUTRAL
    }
}
