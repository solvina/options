package cz.solvina.options.adapters.outbound.persistence.postgres.repository

import cz.solvina.options.adapters.outbound.persistence.postgres.entity.FillAuditEntity
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant
import java.util.UUID

interface FillAuditRepository : JpaRepository<FillAuditEntity, UUID> {
    @Query("SELECT a FROM FillAuditEntity a WHERE a.filledAt >= :since AND a.d1At IS NULL ORDER BY a.filledAt")
    fun findIncomplete(
        @Param("since") since: Instant,
    ): List<FillAuditEntity>
}
