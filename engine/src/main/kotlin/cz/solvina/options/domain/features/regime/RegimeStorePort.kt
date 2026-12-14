package cz.solvina.options.domain.features.regime

/**
 * Persistence of computed regimes (table `symbol_regime`, one row per symbol per bar date). Lets a
 * restarted engine reuse today's regimes without re-fetching price history, and keeps the daily
 * history for later evaluation of the directional gate.
 */
interface RegimeStorePort {
    suspend fun save(
        symbol: String,
        signal: RegimeSignal,
    )

    /** The most recently computed regime per symbol. */
    suspend fun loadLatest(): Map<String, RegimeSignal>
}
