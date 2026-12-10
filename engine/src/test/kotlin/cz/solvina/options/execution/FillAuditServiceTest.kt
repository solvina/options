package cz.solvina.options.execution

import cz.solvina.options.domain.features.execution.audit.FillAudit
import cz.solvina.options.domain.features.execution.audit.FillAuditMath
import cz.solvina.options.domain.features.execution.audit.FillAuditPort
import cz.solvina.options.domain.features.execution.audit.FillAuditService
import cz.solvina.options.domain.features.execution.audit.FillObservation
import cz.solvina.options.domain.features.execution.audit.Markout
import cz.solvina.options.domain.features.execution.audit.MarkoutPoint
import cz.solvina.options.domain.features.execution.model.TradeExecutionRequest
import cz.solvina.options.domain.features.market.MarketDataPort
import cz.solvina.options.domain.features.spread.model.StrategyId
import cz.solvina.options.domain.features.universe.UniversePort
import cz.solvina.options.domain.models.Money
import cz.solvina.options.domain.models.OptionContract
import cz.solvina.options.domain.models.OptionType
import cz.solvina.options.domain.models.Symbol
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FillAuditServiceTest {
    private class SettableClock(
        var now: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private class InMemoryFillAuditPort : FillAuditPort {
        val rows = linkedMapOf<UUID, FillAudit>()

        override suspend fun save(audit: FillAudit) = audit.also { rows[it.id] = it }

        override suspend fun findIncomplete(since: Instant) = rows.values.filter { !it.filledAt.isBefore(since) && !it.complete }

        override suspend fun saveMarkout(
            auditId: UUID,
            markout: Markout,
            point: MarkoutPoint,
        ) {
            rows.computeIfPresent(auditId) { _, a -> a.copy(markouts = a.markouts + (markout to point)) }
        }
    }

    private val signalAt = Instant.parse("2026-12-09T15:00:00Z")
    private val clock = SettableClock(signalAt.plusSeconds(120))
    private val port = InMemoryFillAuditPort()
    private val market = mockk<MarketDataPort>()
    private val universe = mockk<UniversePort>().also { every { it.isMarketOpen(any()) } returns true }
    private val service = FillAuditService(port, market, universe, clock, adverseMovePct = 0.005)

    private val nvda = Symbol("NVDA")
    private val expiry = LocalDate.of(2027, 1, 15)

    private fun request(
        type: OptionType,
        spot: String = "100",
    ) = TradeExecutionRequest(
        soldContract = OptionContract(nvda, expiry, BigDecimal(if (type == OptionType.PUT) "95" else "105"), type),
        boughtContract = OptionContract(nvda, expiry, BigDecimal(if (type == OptionType.PUT) "90" else "110"), type),
        underlyingSymbol = nvda,
        strategyId = if (type == OptionType.PUT) StrategyId.BULL_PUT else StrategyId.BEAR_CALL,
        targetCredit = BigDecimal("1.20"),
        floorCredit = BigDecimal("1.10"),
        maxRiskPerShare = BigDecimal("3.80"),
        ivRankAtEntry = 55.0,
        soldBid = BigDecimal("2.00"),
        soldAsk = BigDecimal("2.20"),
        boughtBid = BigDecimal("0.85"),
        boughtAsk = BigDecimal("0.95"),
        boughtMid = BigDecimal("0.90"),
        underlyingPriceAtEntry = BigDecimal(spot),
        soldDeltaAtSignal = if (type == OptionType.PUT) -0.25 else 0.25,
        signalAt = signalAt,
    )

    private fun fill(spot: String?) =
        FillObservation(
            spreadId = UUID.randomUUID(),
            orderId = 7,
            filledAt = clock.now,
            spotAtFill = spot?.let { BigDecimal(it) },
            shortDeltaAtFill = -0.29,
            midAtSubmit = BigDecimal("1.18"),
            fillCredit = BigDecimal("1.25"),
        )

    @Test
    fun `move against is down for a put, up for a call`() {
        assertEquals(0.01, FillAuditMath.moveAgainst(OptionType.PUT, BigDecimal("100"), BigDecimal("99"))!!, 1e-9)
        assertEquals(-0.01, FillAuditMath.moveAgainst(OptionType.CALL, BigDecimal("100"), BigDecimal("99"))!!, 1e-9)
        assertNull(FillAuditMath.moveAgainst(OptionType.PUT, BigDecimal("100"), null))
    }

    @Test
    fun `a bull put filled after the underlying fell more than 0_5 percent is adverse`() =
        runTest {
            val audit = assertNotNull(service.recordFill(request(OptionType.PUT), fill("99.40")))

            assertTrue(audit.adverse)
            assertEquals(0.006, audit.moveAgainstPct!!, 1e-9)
            assertEquals(signalAt, audit.signalAt)
            assertEquals(-0.25, audit.shortDeltaAtSignal)
            assertEquals(-0.29, audit.shortDeltaAtFill)
            assertEquals(BigDecimal("1.20"), audit.midAtSignal)
            assertEquals(BigDecimal("1.25"), audit.fillCredit)
            assertEquals(1, port.rows.size)
        }

    @Test
    fun `a bear call filled after the underlying fell is not adverse`() =
        runTest {
            val audit = assertNotNull(service.recordFill(request(OptionType.CALL), fill("99.40")))
            assertFalse(audit.adverse)
            assertEquals(-0.006, audit.moveAgainstPct!!, 1e-9)
        }

    @Test
    fun `without a spot from the loop the audit takes a snapshot`() =
        runTest {
            coEvery { market.getUnderlyingPrice(nvda) } returns Money(BigDecimal("100.80"))
            val audit = assertNotNull(service.recordFill(request(OptionType.CALL), fill(null)))
            assertEquals(BigDecimal("100.80"), audit.spotAtFill)
            assertTrue(audit.adverse, "a call filled after a 0.8% rise")
        }

    @Test
    fun `mark-outs are taken when due and only while the market is open`() =
        runTest {
            coEvery { market.getUnderlyingPrice(nvda) } returns Money(BigDecimal("99.00"))
            coEvery { market.getOptionMidLive(any()) } answers {
                val c = firstArg<OptionContract>()
                Money(if (c.strike == BigDecimal("95")) BigDecimal("2.30") else BigDecimal("0.95"))
            }
            val audit = assertNotNull(service.recordFill(request(OptionType.PUT), fill("100")))
            val filled = audit.filledAt

            clock.now = filled.plus(Duration.ofMinutes(4))
            assertEquals(0, service.takeDueMarkouts(), "nothing due before 5 min")

            clock.now = filled.plus(Duration.ofMinutes(6))
            assertEquals(1, service.takeDueMarkouts())
            val marks = port.rows.getValue(audit.id).markouts
            val m5 = marks.getValue(Markout.M5)
            assertEquals(BigDecimal("1.3500"), m5.spreadMid)
            assertEquals(BigDecimal("99.00"), m5.spot)

            every { universe.isMarketOpen(nvda) } returns false
            clock.now = filled.plus(Duration.ofHours(2))
            assertEquals(0, service.takeDueMarkouts(), "market closed: wait for the next open pass")

            every { universe.isMarketOpen(nvda) } returns true
            clock.now = filled.plus(Duration.ofDays(1).plusMinutes(1))
            assertEquals(2, service.takeDueMarkouts(), "the late 1 h and the 1 day mark-out together")
            val done = port.rows.getValue(audit.id)
            assertTrue(done.complete)
            assertEquals(0, service.takeDueMarkouts())
        }

    @Test
    fun `the journal line carries the comparison`() {
        val a =
            FillAudit(
                spreadId = null,
                orderId = 1,
                symbol = nvda,
                strategyId = StrategyId.BULL_PUT,
                optionType = OptionType.PUT,
                expiry = expiry,
                shortStrike = BigDecimal("95"),
                longStrike = BigDecimal("90"),
                signalAt = signalAt,
                filledAt = signalAt.plusSeconds(90),
                spotAtSignal = BigDecimal("100"),
                spotAtFill = BigDecimal("99.4"),
                shortDeltaAtSignal = -0.25,
                shortDeltaAtFill = -0.29,
                midAtSignal = BigDecimal("1.20"),
                midAtSubmit = BigDecimal("1.18"),
                fillCredit = BigDecimal("1.25"),
                moveAgainstPct = 0.006,
                adverse = true,
            )
        val line = FillAuditService.line(a)
        assertTrue(line.startsWith("FILLAUDIT NVDA 95P/90P"), line)
        assertTrue("against=+0.60%" in line && "secs=90" in line && line.endsWith("ADVERSE"), line)
    }
}
