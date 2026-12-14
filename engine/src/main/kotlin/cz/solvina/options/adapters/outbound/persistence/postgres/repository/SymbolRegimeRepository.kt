package cz.solvina.options.adapters.outbound.persistence.postgres.repository

import cz.solvina.options.adapters.outbound.persistence.postgres.entity.SymbolRegimeEntity
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.time.LocalDate
import java.util.UUID

interface SymbolRegimeRepository : JpaRepository<SymbolRegimeEntity, UUID> {
    fun findBySymbolAndAsOf(
        symbol: String,
        asOf: LocalDate,
    ): SymbolRegimeEntity?

    /** Latest computed row per symbol. */
    @Query(
        value = "SELECT DISTINCT ON (symbol) * FROM symbol_regime ORDER BY symbol, computed_at DESC",
        nativeQuery = true,
    )
    fun findLatestPerSymbol(): List<SymbolRegimeEntity>
}
