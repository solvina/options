package cz.solvina.options.regime

import cz.solvina.options.domain.features.regime.DirectionalBias
import cz.solvina.options.domain.features.regime.PriceHistoryPort
import cz.solvina.options.domain.features.regime.RegimeConfig
import cz.solvina.options.domain.features.regime.RegimeSignal
import cz.solvina.options.domain.features.regime.RegimeStorePort
import cz.solvina.options.domain.features.regime.TrendRegime
import cz.solvina.options.domain.features.regime.TrendRegimeService
import cz.solvina.options.domain.models.HistoricalBar
import cz.solvina.options.domain.models.Symbol
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fail-closed regime freshness + persistence (2026-12-14). */
class RegimeFreshnessTest {
    private val sym = Symbol("GOOGL")
    private val now = Instant.parse("2026-12-15T08:00:00Z")
    private val today = LocalDate.of(2026, 12, 15)

    private class MutableClock(
        var instant: Instant,
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant() = instant
    }

    private class FakeStore : RegimeStorePort {
        val saved = mutableMapOf<String, RegimeSignal>()

        override suspend fun save(
            symbol: String,
            signal: RegimeSignal,
        ) {
            saved[symbol] = signal
        }

        override suspend fun loadLatest() = saved.toMap()
    }

    private fun falling(
        n: Int,
        lastDate: LocalDate,
    ) = (0 until n).map { i -> HistoricalBar(lastDate.minusDays((n - 1 - i).toLong()), BigDecimal(400 - i), null) }

    private fun port(bars: () -> List<HistoricalBar>) =
        object : PriceHistoryPort {
            override fun fetchDailyPriceBars(
                symbol: Symbol,
                days: Int,
            ): Flow<HistoricalBar> = bars().asFlow()
        }

    private val failing =
        object : PriceHistoryPort {
            override fun fetchDailyPriceBars(
                symbol: Symbol,
                days: Int,
            ): Flow<HistoricalBar> = flow { throw IllegalStateException("Timed out waiting for 600000 ms") }
        }

    @Test
    fun `missing regime is not fresh`() {
        val svc = TrendRegimeService(port { emptyList() }, RegimeConfig(gatingEnabled = true), FakeStore(), MutableClock(now))
        assertNull(svc.freshBiasFor(sym))
        assertEquals(listOf(sym), svc.staleSymbols(listOf(sym)))
    }

    @Test
    fun `successful refresh is fresh, persisted and stamped with the last bar date`() =
        runTest {
            val store = FakeStore()
            val svc =
                TrendRegimeService(port { falling(250, today.minusDays(1)) }, RegimeConfig(gatingEnabled = true), store, MutableClock(now))
            val r = assertNotNull(svc.refresh(sym))
            assertEquals(TrendRegime.DOWNTREND, r.regime)
            assertEquals(today.minusDays(1), r.asOf)
            assertEquals(DirectionalBias.BEARISH, svc.freshBiasFor(sym))
            assertTrue(store.saved.containsKey("GOOGL"))
        }

    @Test
    fun `failed refresh keeps the previous regime instead of a NEUTRAL default and it ages into stale`() =
        runTest {
            val clock = MutableClock(now)
            val store = FakeStore()
            TrendRegimeService(port { falling(250, today.minusDays(1)) }, RegimeConfig(), store, clock).refresh(sym)
            val svc = TrendRegimeService(failing, RegimeConfig(gatingEnabled = true, maxAgeHours = 26), store, clock)
            svc.loadFromStore()

            assertNull(svc.refresh(sym)) // outage
            assertEquals(DirectionalBias.BEARISH, svc.biasFor(sym)) // previous kept, not NEUTRAL
            assertEquals(DirectionalBias.BEARISH, svc.freshBiasFor(sym)) // still within max age

            clock.instant = now.plusSeconds(27 * 3600)
            assertNull(svc.freshBiasFor(sym)) // stale → no entries
        }

    @Test
    fun `truncated history is treated as no data`() =
        runTest {
            val svc =
                TrendRegimeService(
                    port { falling(120, today.minusDays(1)) },
                    RegimeConfig(gatingEnabled = true),
                    FakeStore(),
                    MutableClock(now),
                )
            assertNull(svc.refresh(sym))
            assertNull(svc.freshBiasFor(sym))
        }

    @Test
    fun `regime from an old bar is stale even if just computed`() =
        runTest {
            val svc =
                TrendRegimeService(
                    port { falling(250, today.minusDays(9)) },
                    RegimeConfig(gatingEnabled = true),
                    FakeStore(),
                    MutableClock(now),
                )
            assertNotNull(svc.refresh(sym))
            assertNull(svc.freshBiasFor(sym))
        }
}
