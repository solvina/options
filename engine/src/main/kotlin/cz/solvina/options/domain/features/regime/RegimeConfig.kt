package cz.solvina.options.domain.features.regime

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Market-regime parameters (`regime.*`). Trend (SMA-fast vs SMA-slow) + momentum (RSI) combine into
 * a directional bias. When [gatingEnabled] is true the scanner uses that bias to pick bull put vs
 * bear call per symbol (see ScannerService); when false the signal is observe-only (logged, no gate).
 */
@ConfigurationProperties("regime")
data class RegimeConfig(
    val lookbackDays: Int = 250,
    val smaFast: Int = 50,
    val smaSlow: Int = 200,
    val rsiPeriod: Int = 14,
    val rsiOverbought: Double = 70.0,
    val rsiOversold: Double = 30.0,
    /** false = observe-only (log the bias); true = bias gates strategy selection. */
    val gatingEnabled: Boolean = false,
    /**
     * A symbol's regime older than this (since it was computed) is STALE: with gating on, a stale or
     * missing regime blocks new entries for that symbol — exits are unaffected. Fail-closed since
     * 2026-12-14 (an outage left every symbol on a fail-open NEUTRAL default for a whole session).
     */
    val maxAgeHours: Long = 26,
    /** The newest daily bar behind a regime must be at most this many calendar days old (weekend + holiday). */
    val maxBarAgeDays: Long = 5,
    /** Periodic freshness check: re-compute stale symbols, at most once per this many minutes. */
    val retryMinGapMinutes: Long = 20,
    /** Alert when at least this many symbols are stale (entries for them are paused). */
    val staleAlertThreshold: Int = 10,
)
