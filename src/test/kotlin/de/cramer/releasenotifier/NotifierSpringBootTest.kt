package de.cramer.releasenotifier

import org.springframework.boot.test.context.SpringBootTest
import java.lang.annotation.Inherited

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Inherited
@SpringBootTest(
    // these properties take precedence over a local config/application.properties, which must not affect the tests
    properties = [
        "spring.flyway.locations = /db/migration,/db/{vendor}/migration",
        // do not run the scheduled jobs (against real websites) while the tests are running
        "check.schedule = -",
        "jackett.tvmaze.enabler-update.schedule = -",
    ],
)
annotation class NotifierSpringBootTest
