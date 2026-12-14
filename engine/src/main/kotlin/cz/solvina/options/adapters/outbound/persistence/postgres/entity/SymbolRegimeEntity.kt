package cz.solvina.options.adapters.outbound.persistence.postgres.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A symbol's daily trend regime (v53). */
@Entity
@Table(name = "symbol_regime")
class SymbolRegimeEntity(
    @Id
    var id: UUID = UUID.randomUUID(),
    @Column(columnDefinition = "TEXT", nullable = false)
    var symbol: String = "",
    @Column(name = "as_of", nullable = false)
    var asOf: LocalDate = LocalDate.EPOCH,
    @Column(name = "computed_at", nullable = false)
    var computedAt: Instant = Instant.EPOCH,
    @Column(columnDefinition = "TEXT", nullable = false)
    var regime: String = "",
    @Column(columnDefinition = "TEXT", nullable = false)
    var bias: String = "",
    @Column(precision = 8, scale = 2)
    var rsi: BigDecimal? = null,
    @Column(name = "last_close", precision = 14, scale = 4)
    var lastClose: BigDecimal? = null,
    @Column(name = "sma_fast", precision = 14, scale = 4)
    var smaFast: BigDecimal? = null,
    @Column(name = "sma_slow", precision = 14, scale = 4)
    var smaSlow: BigDecimal? = null,
    @Column(name = "change_10d_pct")
    var change10dPct: Double? = null,
)
