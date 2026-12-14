package cz.solvina.options.adapters.outbound.persistence.postgres

import cz.solvina.options.adapters.outbound.persistence.postgres.entity.SymbolRegimeEntity
import cz.solvina.options.adapters.outbound.persistence.postgres.repository.SymbolRegimeRepository
import cz.solvina.options.domain.features.regime.DirectionalBias
import cz.solvina.options.domain.features.regime.RegimeSignal
import cz.solvina.options.domain.features.regime.RegimeStorePort
import cz.solvina.options.domain.features.regime.TrendRegime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Component

@Component
class SymbolRegimePersistenceAdapter(
    private val repository: SymbolRegimeRepository,
) : RegimeStorePort {
    /** Upsert by (symbol, as_of): a same-day recompute replaces that day's row. */
    override suspend fun save(
        symbol: String,
        signal: RegimeSignal,
    ) {
        val asOf = requireNotNull(signal.asOf) { "regime without asOf" }
        val computedAt = requireNotNull(signal.computedAt) { "regime without computedAt" }
        withContext(Dispatchers.IO) {
            val e = repository.findBySymbolAndAsOf(symbol, asOf) ?: SymbolRegimeEntity(symbol = symbol, asOf = asOf)
            e.computedAt = computedAt
            e.regime = signal.regime.name
            e.bias = signal.bias.name
            e.rsi = signal.rsi
            e.lastClose = signal.lastClose
            e.smaFast = signal.smaFast
            e.smaSlow = signal.smaSlow
            e.change10dPct = signal.change10dPct
            repository.save(e)
        }
    }

    override suspend fun loadLatest(): Map<String, RegimeSignal> =
        withContext(Dispatchers.IO) {
            repository.findLatestPerSymbol().associate { e ->
                e.symbol to
                    RegimeSignal(
                        regime = TrendRegime.valueOf(e.regime),
                        lastClose = e.lastClose,
                        smaFast = e.smaFast,
                        smaSlow = e.smaSlow,
                        rsi = e.rsi,
                        bias = DirectionalBias.valueOf(e.bias),
                        change10dPct = e.change10dPct,
                        asOf = e.asOf,
                        computedAt = e.computedAt,
                    )
            }
        }
}
