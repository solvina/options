package cz.solvina.options.domain.features.execution.audit

import cz.solvina.options.domain.features.execution.model.TradeExecutionRequest
import cz.solvina.options.domain.features.market.MarketDataPort
import cz.solvina.options.domain.features.universe.UniversePort
import cz.solvina.options.domain.models.OptionContract
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.withTimeoutOrNull
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}
private val tradeLogger = KotlinLogging.logger("TRADES")

/** What the execution loop knew when an entry filled. */
data class FillObservation(
    val spreadId: UUID?,
    val orderId: Int?,
    val filledAt: Instant,
    val spotAtFill: BigDecimal?,
    val shortDeltaAtFill: Double?,
    val midAtSubmit: BigDecimal?,
    val fillCredit: BigDecimal,
)

/**
 * Records the adverse-selection audit of every filled entry and takes its mark-outs. Observe-only:
 * nothing here influences an order, and every failure is logged and swallowed.
 */
@Service
class FillAuditService(
    private val port: FillAuditPort,
    private val marketDataPort: MarketDataPort,
    private val universePort: UniversePort,
    private val clock: Clock,
    /** Underlying move against the position between signal and fill that flags a fill as adverse. */
    @Value("\${fill-audit.adverse-move-pct:0.005}") private val adverseMovePct: Double,
) {
    suspend fun recordFill(
        request: TradeExecutionRequest,
        fill: FillObservation,
    ): FillAudit? =
        runCatching {
            val type = request.soldContract.type
            // The fill can land before the loop's first underlying tick; take a snapshot then.
            val spotAtFill =
                fill.spotAtFill
                    ?: runCatching { marketDataPort.getUnderlyingPrice(request.underlyingSymbol).amount }.getOrNull()
            val against = FillAuditMath.moveAgainst(type, request.underlyingPriceAtEntry, spotAtFill)
            val audit =
                FillAudit(
                    spreadId = fill.spreadId,
                    orderId = fill.orderId,
                    symbol = request.underlyingSymbol,
                    strategyId = request.strategyId,
                    optionType = type,
                    expiry = request.soldContract.expiry,
                    shortStrike = request.soldContract.strike,
                    longStrike = request.boughtContract.strike,
                    signalAt = request.signalAt ?: fill.filledAt,
                    filledAt = fill.filledAt,
                    spotAtSignal = request.underlyingPriceAtEntry,
                    spotAtFill = spotAtFill,
                    shortDeltaAtSignal = request.soldDeltaAtSignal,
                    shortDeltaAtFill = fill.shortDeltaAtFill,
                    midAtSignal = request.targetCredit,
                    midAtSubmit = fill.midAtSubmit,
                    fillCredit = fill.fillCredit,
                    moveAgainstPct = against,
                    adverse = against != null && against > adverseMovePct,
                )
            port.save(audit).also { tradeLogger.info { line(it) } }
        }.onFailure { logger.warn(it) { "[${request.underlyingSymbol}] fill audit not recorded: ${it.message}" } }
            .getOrNull()

    /**
     * Takes every due mark-out of the last [lookback] whose market is open. A mark-out that falls
     * outside market hours (e.g. +1 day landing on a Saturday) is taken at the next open pass and
     * keeps its real timestamp. Returns the number taken.
     */
    suspend fun takeDueMarkouts(lookback: Duration = Duration.ofDays(5)): Int {
        val now = Instant.now(clock)
        var taken = 0
        for (audit in port.findIncomplete(now.minus(lookback))) {
            val due = audit.dueMarkouts(now)
            if (due.isEmpty() || !universePort.isMarketOpen(audit.symbol)) continue
            val point =
                withTimeoutOrNull(20.seconds) { runCatching { snapshot(audit) }.getOrNull() }
                    ?: MarkoutPoint(now, null, null)
            for (m in due) {
                port.saveMarkout(audit.id, m, point)
                taken++
                tradeLogger.info { markoutLine(audit, m, point) }
            }
        }
        return taken
    }

    private suspend fun snapshot(audit: FillAudit): MarkoutPoint {
        val sold = OptionContract(audit.symbol, audit.expiry, audit.shortStrike, audit.optionType)
        val bought = OptionContract(audit.symbol, audit.expiry, audit.longStrike, audit.optionType)
        val spot = runCatching { marketDataPort.getUnderlyingPrice(audit.symbol).amount }.getOrNull()
        val soldMid = marketDataPort.getOptionMidLive(sold)?.amount
        val boughtMid = marketDataPort.getOptionMidLive(bought)?.amount
        val mid =
            if (soldMid != null && boughtMid != null) {
                soldMid.subtract(boughtMid).max(BigDecimal.ZERO).setScale(4, RoundingMode.HALF_UP)
            } else {
                null
            }
        return MarkoutPoint(Instant.now(clock), mid, spot)
    }

    companion object {
        private fun pct(v: Double?) = v?.let { "%+.2f%%".format(it * 100) } ?: "n/a"

        private fun num(v: Any?) = v?.toString() ?: "n/a"

        fun line(a: FillAudit): String =
            "FILLAUDIT ${a.symbol} ${a.shortStrike}${a.optionType.ibkrCode}/${a.longStrike}${a.optionType.ibkrCode}" +
                "  spot=${a.spotAtSignal}->${num(a.spotAtFill)}  against=${pct(a.moveAgainstPct)}" +
                "  delta=${num(a.shortDeltaAtSignal?.let { "%.3f".format(it) })}->" +
                num(a.shortDeltaAtFill?.let { "%.3f".format(it) }) +
                "  mid=${a.midAtSignal}/${num(a.midAtSubmit)}  fill=${a.fillCredit}" +
                "  secs=${Duration.between(a.signalAt, a.filledAt).seconds}" +
                (if (a.adverse) "  ADVERSE" else "")

        /** Mark-out P&L per share for a short credit spread: fill credit − mid now (positive = in our favour). */
        fun markoutLine(
            a: FillAudit,
            m: Markout,
            p: MarkoutPoint,
        ): String =
            "MARKOUT ${m.name.padEnd(2)} ${a.symbol} ${a.shortStrike}${a.optionType.ibkrCode}/${a.longStrike}${a.optionType.ibkrCode}" +
                "  fill=${a.fillCredit}  mid=${num(p.spreadMid)}  pnl=${num(p.spreadMid?.let { a.fillCredit.subtract(it) })}" +
                "  spot=${num(p.spot)}"
    }
}
