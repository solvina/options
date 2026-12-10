package cz.solvina.options.adapters.outbound.persistence.postgres

import cz.solvina.options.adapters.outbound.persistence.postgres.entity.FillAuditEntity
import cz.solvina.options.adapters.outbound.persistence.postgres.repository.FillAuditRepository
import cz.solvina.options.domain.features.execution.audit.FillAudit
import cz.solvina.options.domain.features.execution.audit.FillAuditPort
import cz.solvina.options.domain.features.execution.audit.Markout
import cz.solvina.options.domain.features.execution.audit.MarkoutPoint
import cz.solvina.options.domain.features.spread.model.StrategyId
import cz.solvina.options.domain.models.OptionType
import cz.solvina.options.domain.models.Symbol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

@Component
class FillAuditPersistenceAdapter(
    private val repository: FillAuditRepository,
) : FillAuditPort {
    override suspend fun save(audit: FillAudit): FillAudit = withContext(Dispatchers.IO) { repository.save(audit.toEntity()).toDomain() }

    override suspend fun findIncomplete(since: Instant): List<FillAudit> =
        withContext(Dispatchers.IO) { repository.findIncomplete(since).map { it.toDomain() } }

    override suspend fun saveMarkout(
        auditId: UUID,
        markout: Markout,
        point: MarkoutPoint,
    ) {
        withContext(Dispatchers.IO) {
            val e = repository.findById(auditId).orElse(null) ?: return@withContext
            when (markout) {
                Markout.M5 -> {
                    e.m5At = point.at
                    e.m5Mid = point.spreadMid
                    e.m5Spot = point.spot
                }
                Markout.H1 -> {
                    e.h1At = point.at
                    e.h1Mid = point.spreadMid
                    e.h1Spot = point.spot
                }
                Markout.D1 -> {
                    e.d1At = point.at
                    e.d1Mid = point.spreadMid
                    e.d1Spot = point.spot
                }
            }
            repository.save(e)
        }
    }

    private fun FillAudit.toEntity() =
        FillAuditEntity(
            id = id,
            spreadId = spreadId,
            orderId = orderId,
            symbol = symbol.value,
            strategyId = strategyId.name,
            optionType = optionType.name,
            expiry = expiry,
            shortStrike = shortStrike,
            longStrike = longStrike,
            signalAt = signalAt,
            filledAt = filledAt,
            spotAtSignal = spotAtSignal,
            spotAtFill = spotAtFill,
            shortDeltaAtSignal = shortDeltaAtSignal,
            shortDeltaAtFill = shortDeltaAtFill,
            midAtSignal = midAtSignal,
            midAtSubmit = midAtSubmit,
            fillCredit = fillCredit,
            moveAgainstPct = moveAgainstPct,
            adverse = adverse,
        )

    private fun FillAuditEntity.toDomain(): FillAudit {
        val marks =
            buildMap {
                m5At?.let { put(Markout.M5, MarkoutPoint(it, m5Mid, m5Spot)) }
                h1At?.let { put(Markout.H1, MarkoutPoint(it, h1Mid, h1Spot)) }
                d1At?.let { put(Markout.D1, MarkoutPoint(it, d1Mid, d1Spot)) }
            }
        return FillAudit(
            id = id,
            spreadId = spreadId,
            orderId = orderId,
            symbol = Symbol(symbol),
            strategyId = StrategyId.valueOf(strategyId),
            optionType = OptionType.valueOf(optionType),
            expiry = expiry,
            shortStrike = shortStrike,
            longStrike = longStrike,
            signalAt = signalAt,
            filledAt = filledAt,
            spotAtSignal = spotAtSignal,
            spotAtFill = spotAtFill,
            shortDeltaAtSignal = shortDeltaAtSignal,
            shortDeltaAtFill = shortDeltaAtFill,
            midAtSignal = midAtSignal,
            midAtSubmit = midAtSubmit,
            fillCredit = fillCredit,
            moveAgainstPct = moveAgainstPct,
            adverse = adverse,
            markouts = marks,
        )
    }
}
