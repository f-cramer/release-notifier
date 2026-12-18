package de.cramer.releasenotifier.configurations

import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

@Configuration
class HealthCheckConfiguration : WebMvcConfigurer {

    // the health checker of the Docker image requests / unless THC_PATH is set, and a default for THC_PATH cannot be
    // put into the image, because the health check does not run through the launcher that applies such defaults
    override fun addViewControllers(registry: ViewControllerRegistry) {
        registry.addViewController("/").setViewName("forward:/actuator/health")
    }
}
