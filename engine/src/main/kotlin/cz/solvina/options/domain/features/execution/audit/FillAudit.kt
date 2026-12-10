package cz.solvina.options.domain.features.execution.audit

import cz.solvina.options.domain.features.spread.model.StrategyId
import cz.solvina.options.domain.models.OptionType
import cz.solvina.options.domain.models.Symbol
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Adverse-selection audit of one filled entry (rule 6 of the resting-order guard, 2026-12-09).
 *
 * A resting credit-spread limit tends to fill when the market moves against it: a bull put fills
 * as the underlying falls toward the short strike, a bear call as it rises. Paper cannot show this
 * (its simulator never fills inside the spread), so this record exists for the live test — and it
 * builds a paper baseline meanwhile.
 *
 * Signal = the re-priced request the order was launched from (S0, D0, mid). Fill = what the
 * execution loop last saw when the fill arrived. Mark-outs = the spread mid and spot 5 min, 1 h and
 * 1 day later: a fill that keeps losing value after the fill was adversely selected.
 */
data class FillAudit(
    val id: UUID = UUID.randomUUID(),
    val spreadId: UUID?,
    val orderId: Int?,
    val symbol: Symbol,
    val strategyId: StrategyId,
    val optionType: OptionType,
    val expiry: LocalDate,
    val shortStrike: BigDecimal,
    val longStrike: BigDecimal,
    val signalAt: Instant,
    val filledAt: Instant,
    /** Underlying at signal (S0) and at fill. */
    val spotAtSignal: BigDecimal,
    val spotAtFill: BigDecimal?,
    /** Short-leg delta at signal (D0) and at fill. */
    val shortDeltaAtSignal: Double?,
    val shortDeltaAtFill: Double?,
    /** Spread mid the order was priced from, the fresh mid at submission, and the gross fill credit. */
    val midAtSignal: BigDecimal,
    val midAtSubmit: BigDecimal?,
    val fillCredit: BigDecimal,
    /** Underlying move between signal and fill, positive = against the position (toward the short strike). */
    val moveAgainstPct: Double?,
    val adverse: Boolean,
    val markouts: Map<Markout, MarkoutPoint> = emptyMap(),
) {
    /** Mark-outs still to take at [now]: due and not yet recorded. */
    fun dueMarkouts(now: Instant): List<Markout> = Markout.entries.filter { it !in markouts && !now.isBefore(filledAt.plus(it.after)) }

    val complete: Boolean get() = Markout.entries.all { it in markouts }
}

enum class Markout(
    val after: Duration,
) {
    M5(Duration.ofMinutes(5)),
    H1(Duration.ofHours(1)),
    D1(Duration.ofDays(1)),
}

/** Spread mid (cost to close, per share) and spot when a mark-out was taken; null = no quote. */
data class MarkoutPoint(
    val at: Instant,
    val spreadMid: BigDecimal?,
    val spot: BigDecimal?,
)

object FillAuditMath {
    /**
     * Underlying move from [signal] to [fill] as a fraction of [signal], signed so that positive is
     * AGAINST the short leg: down for a put (bull put), up for a call (bear call).
     */
    fun moveAgainst(
        type: OptionType,
        signal: BigDecimal,
        fill: BigDecimal?,
    ): Double? {
        if (fill == null || signal.signum() <= 0) return null
        val move = (fill.toDouble() - signal.toDouble()) / signal.toDouble()
        return if (type == OptionType.PUT) -move else move
    }
}

interface FillAuditPort {
    suspend fun save(audit: FillAudit): FillAudit

    /** Audits filled since [since] with at least one mark-out still missing. */
    suspend fun findIncomplete(since: Instant): List<FillAudit>

    suspend fun saveMarkout(
        auditId: UUID,
        markout: Markout,
        point: MarkoutPoint,
    )
}
