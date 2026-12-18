package de.cramer.releasenotifier.configurations

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

@Configuration
class ClockConfiguration {

    // the default zone is also the one the cron expressions of @Scheduled are evaluated in
    @Bean
    fun clock(): Clock = Clock.systemDefaultZone()
}
