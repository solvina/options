package cz.solvina.options.adapters.outbound.persistence.postgres.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Adverse-selection audit of one filled entry (v52). */
@Entity
@Table(name = "fill_audit")
class FillAuditEntity(
    @Id
    var id: UUID = UUID.randomUUID(),
    @Column(name = "spread_id")
    var spreadId: UUID? = null,
    @Column(name = "order_id")
    var orderId: Int? = null,
    @Column(columnDefinition = "TEXT", nullable = false)
    var symbol: String = "",
    @Column(name = "strategy_id", columnDefinition = "TEXT", nullable = false)
    var strategyId: String = "",
    @Column(name = "option_type", columnDefinition = "TEXT", nullable = false)
    var optionType: String = "",
    @Column(nullable = false)
    var expiry: LocalDate = LocalDate.EPOCH,
    @Column(name = "short_strike", nullable = false)
    var shortStrike: BigDecimal = BigDecimal.ZERO,
    @Column(name = "long_strike", nullable = false)
    var longStrike: BigDecimal = BigDecimal.ZERO,
    @Column(name = "signal_at", nullable = false)
    var signalAt: Instant = Instant.EPOCH,
    @Column(name = "filled_at", nullable = false)
    var filledAt: Instant = Instant.EPOCH,
    @Column(name = "spot_at_signal", nullable = false)
    var spotAtSignal: BigDecimal = BigDecimal.ZERO,
    @Column(name = "spot_at_fill")
    var spotAtFill: BigDecimal? = null,
    @Column(name = "short_delta_at_signal")
    var shortDeltaAtSignal: Double? = null,
    @Column(name = "short_delta_at_fill")
    var shortDeltaAtFill: Double? = null,
    @Column(name = "mid_at_signal", nullable = false)
    var midAtSignal: BigDecimal = BigDecimal.ZERO,
    @Column(name = "mid_at_submit")
    var midAtSubmit: BigDecimal? = null,
    @Column(name = "fill_credit", nullable = false)
    var fillCredit: BigDecimal = BigDecimal.ZERO,
    @Column(name = "move_against_pct")
    var moveAgainstPct: Double? = null,
    @Column(nullable = false)
    var adverse: Boolean = false,
    @Column(name = "m5_at") var m5At: Instant? = null,
    @Column(name = "m5_mid") var m5Mid: BigDecimal? = null,
    @Column(name = "m5_spot") var m5Spot: BigDecimal? = null,
    @Column(name = "h1_at") var h1At: Instant? = null,
    @Column(name = "h1_mid") var h1Mid: BigDecimal? = null,
    @Column(name = "h1_spot") var h1Spot: BigDecimal? = null,
    @Column(name = "d1_at") var d1At: Instant? = null,
    @Column(name = "d1_mid") var d1Mid: BigDecimal? = null,
    @Column(name = "d1_spot") var d1Spot: BigDecimal? = null,
)
