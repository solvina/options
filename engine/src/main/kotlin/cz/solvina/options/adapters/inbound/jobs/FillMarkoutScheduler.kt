package cz.solvina.options.adapters.inbound.jobs

import cz.solvina.options.domain.features.connection.status.ConnectionStatusPort
import cz.solvina.options.domain.features.execution.audit.FillAuditService
import cz.solvina.options.shared.scheduling.runScheduled
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

private val logger = KotlinLogging.logger {}

/**
 * Every minute: takes the fill audit's due mark-outs (5 min, 1 h, 1 day after each fill). Cheap when
 * nothing is due — one indexed query; quotes are only requested for audits with a mark-out due and
 * their market open.
 */
@Component
class FillMarkoutScheduler(
    private val service: FillAuditService,
    private val connectionStatusPort: ConnectionStatusPort,
) {
    private val running = AtomicBoolean(false)

    @Scheduled(cron = "30 * * * * MON-FRI", scheduler = "backgroundTaskScheduler")
    fun run() {
        if (!connectionStatusPort.isConnected()) return
        if (!running.compareAndSet(false, true)) return
        try {
            runScheduled(name = "Fill mark-outs", timeout = 5.minutes, expectedPeriod = 72.hours) {
                val n = service.takeDueMarkouts()
                if (n > 0) logger.info { "Fill mark-outs: $n taken" }
            }
        } catch (e: Exception) {
            logger.error(e) { "Fill mark-outs failed: ${e.message}" }
        } finally {
            running.set(false)
        }
    }
}
