package de.cramer.releasenotifier.services

import de.cramer.releasenotifier.utils.Message
import kotlinx.html.body
import kotlinx.html.html
import kotlinx.html.pre
import kotlinx.html.stream.createHTML
import org.slf4j.Logger
import org.springframework.aop.framework.AopProxyUtils
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.ApplicationEventPublisher
import org.springframework.core.task.AsyncTaskExecutor
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.Callable

@Service
class CheckConfiguration(
    private val eventPublisher: ApplicationEventPublisher,
    private val checkerServices: List<CheckerService>,
    @Qualifier("applicationTaskExecutor") private val executor: AsyncTaskExecutor,
    private val healthIndicator: CheckHealthIndicator,
    private val log: Logger,
) {

    @Scheduled(cron = $$"${check.schedule:-}")
    fun check() {
        checkerServices.map {
            executor.submit(
                Callable {
                    val type = AopProxyUtils.ultimateTargetClass(it).simpleName
                    log.trace("[{}] starting check", type)
                    try {
                        val result = it.check()
                        result.messages + result.exceptions.map { t -> t.createMessage(it) }
                    } catch (t: Throwable) {
                        log.error(t.message, t)
                        listOf(t.createMessage(it))
                    }.apply {
                        log.trace("[{}] finished check", type)
                    }
                },
            )
        }.asSequence()
            .flatMap { it.get() }
            .forEach { eventPublisher.publishEvent(it) }
        // failures of single checker services are reported by message, so the run still counts as completed
        healthIndicator.runCompleted()
    }

    private fun Throwable.createMessage(checkerService: CheckerService): Message {
        val type = AopProxyUtils.ultimateTargetClass(checkerService).name
        val message = createHTML().html {
            body {
                pre {
                    val writer = StringWriter()
                    this@createMessage.printStackTrace(PrintWriter(writer, true))
                    text(writer.toString())
                }
            }
        }
        return Message(
            "Exception while running checker service of type $type",
            message,
            true,
        )
    }
}
