package de.cramer.releasenotifier.services

import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.support.CronExpression
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime

/**
 * Reports the check as down when a scheduled run has not completed in time, e.g. because a run hangs.
 *
 * A run is due at the next execution of the schedule after the previous completed run (or the start of the
 * application) and has to complete within the grace period after that.
 */
@Component
class CheckHealthIndicator(
    @Value($$"${check.schedule:-}") schedule: String,
    @Value($$"${check.health.grace-period:PT30M}") private val gracePeriod: Duration,
    private val clock: Clock,
) : HealthIndicator {

    private val cronExpression = schedule.takeUnless { it == Scheduled.CRON_DISABLED }?.let { CronExpression.parse(it) }

    @Volatile
    private var lastCompletedRun: Instant? = null

    private val start = clock.instant()

    fun runCompleted() {
        lastCompletedRun = clock.instant()
    }

    override fun health(): Health {
        val cronExpression = cronExpression ?: return Health.unknown().withDetail("reason", "check schedule is disabled").build()
        val lastCompletedRun = lastCompletedRun
        val nextRun = cronExpression.next(ZonedDateTime.ofInstant(lastCompletedRun ?: start, clock.zone))
            ?: return Health.unknown().withDetail("reason", "check schedule has no further runs").build()
        val deadline = nextRun.toInstant() + gracePeriod

        val builder = if (clock.instant().isAfter(deadline)) Health.down() else Health.up()
        lastCompletedRun?.let { builder.withDetail("lastCompletedRun", it) }
        return builder.withDetail("nextRunDeadline", deadline).build()
    }
}
