package cz.solvina.options.domain.features.aireview

import org.springframework.stereotype.Component
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * When pool decisions actually ran. A decision cannot interleave with a scan, so one scheduled for
 * 15:00 New York can run minutes late (12-07: 15:08). Until it has run it is still ahead, and a
 * title qualifying in that gap must be reviewed, not SKIPPED as "after the final decision" —
 * PLTR 160/155P qualified at 15:03, got no review and was ranked first at 15:08.
 *
 * In memory: after a restart nothing is known to have run, so a decision just past its scheduled
 * time counts as pending (a harmless extra review at worst).
 */
@Component
class PoolDecisionLog {
    private val runs = CopyOnWriteArrayList<Instant>()

    fun markRun(at: Instant) {
        runs += at
        // Only today's matter; keep the list from growing for ever.
        val cutoff = at.minusSeconds(2 * 24 * 3600)
        runs.removeIf { it.isBefore(cutoff) }
    }

    /** True when a decision ran at or after [scheduled] (the decision for that slot has happened). */
    fun ranSince(scheduled: Instant): Boolean = runs.any { !it.isBefore(scheduled) }
}
