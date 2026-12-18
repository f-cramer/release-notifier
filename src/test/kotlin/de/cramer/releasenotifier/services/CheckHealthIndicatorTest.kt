package de.cramer.releasenotifier.services

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.prop
import org.junit.jupiter.api.Test
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.Status
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class CheckHealthIndicatorTest {

    private val clock = MutableClock(Instant.parse("2026-01-01T10:00:00Z"))

    // runs every 15 minutes, so the first run after the start is due at 10:15, it has to complete until 10:45
    private val healthIndicator = CheckHealthIndicator("0 */15 * * * *", Duration.ofMinutes(30), clock)

    @Test
    fun `is up while the first run is not overdue`() {
        clock.instant = Instant.parse("2026-01-01T10:45:00Z")

        assertThat(healthIndicator.health()).prop(Health::getStatus).isEqualTo(Status.UP)
    }

    @Test
    fun `is down when the first run is overdue`() {
        clock.instant = Instant.parse("2026-01-01T10:45:01Z")

        assertThat(healthIndicator.health()).prop(Health::getStatus).isEqualTo(Status.DOWN)
    }

    @Test
    fun `the deadline is computed from the last completed run`() {
        clock.instant = Instant.parse("2026-01-01T10:16:00Z")
        healthIndicator.runCompleted()

        // next run is due at 10:30, so it has to complete until 11:00
        clock.instant = Instant.parse("2026-01-01T11:00:00Z")
        assertThat(healthIndicator.health()).prop(Health::getStatus).isEqualTo(Status.UP)

        clock.instant = Instant.parse("2026-01-01T11:00:01Z")
        assertThat(healthIndicator.health()).prop(Health::getStatus).isEqualTo(Status.DOWN)
    }

    @Test
    fun `is unknown when the schedule is disabled`() {
        val healthIndicator = CheckHealthIndicator("-", Duration.ofMinutes(30), clock)

        assertThat(healthIndicator.health()).prop(Health::getStatus).isEqualTo(Status.UNKNOWN)
    }

    private class MutableClock(var instant: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = throw UnsupportedOperationException()

        override fun instant(): Instant = instant
    }
}
