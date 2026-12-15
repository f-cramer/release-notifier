package de.cramer.releasenotifier.providers.tabletoptactics

import de.cramer.releasenotifier.providers.tabletoptactics.entities.TabletopTacticsConfiguration
import de.cramer.releasenotifier.providers.tabletoptactics.entities.TabletopTacticsVideo
import org.jsoup.Jsoup
import org.openqa.selenium.By
import org.openqa.selenium.OutputType
import org.openqa.selenium.TimeoutException
import org.openqa.selenium.WebDriver
import org.openqa.selenium.WebElement
import org.openqa.selenium.WindowType
import org.openqa.selenium.firefox.FirefoxDriver
import org.openqa.selenium.firefox.FirefoxOptions
import org.openqa.selenium.remote.NoSuchDriverException
import org.openqa.selenium.remote.RemoteWebDriver
import org.openqa.selenium.support.ui.ExpectedCondition
import org.openqa.selenium.support.ui.ExpectedConditions
import org.openqa.selenium.support.ui.ExpectedConditions.elementToBeClickable
import org.openqa.selenium.support.ui.Wait
import org.openqa.selenium.support.ui.WebDriverWait
import org.slf4j.Logger
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.io.File
import java.net.URI
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Service
class TabletopTacticsConfigurationService(
    @Value($$"${selenium.firefox.binary-path:#{null}}") private val firefoxBinaryPath: String?,
    private val log: Logger,
) {
    private val lock = ReentrantLock()
    private var successiveNoSuchDriverExceptions = 0
    private var successiveTimeouts = 0

    fun update(configuration: TabletopTacticsConfiguration) {
        val options = FirefoxOptions().apply {
            firefoxBinaryPath?.let { setBinary(it) }
            addArguments("-headless")
        }
        lock.withLock {
            val driver = try {
                FirefoxDriver(options).also {
                    successiveNoSuchDriverExceptions = 0
                }
            } catch (e: NoSuchDriverException) {
                successiveNoSuchDriverExceptions++
                if (successiveNoSuchDriverExceptions >= 2) throw e else return
            }

            try {
                val wait = WebDriverWait(driver, Duration.ofMinutes(1))

                driver.get("https://tabletoptactics.tv/log-in/")
                @Suppress("MagicNumber")
                val loginFormReady = ExpectedConditions.numberOfElementsToBeMoreThan(By.cssSelector("form[name=login] input[type=hidden]"), 3)
                wait.until(ExpectedConditions.or(loginFormReady, ExpectedCondition { it.isMaintenancePage() }))
                if (driver.isMaintenancePage()) {
                    log.info("TabletopTactics is in maintenance mode, skipping this run")
                    return
                }

                driver.findElement(By.id("cn-accept-cookie")).click()

                driver.findElement(By.id("user_login")).sendKeys(configuration.username)
                val passwordField = driver.findElement(By.id("user_pass"))
                passwordField.sendKeys(configuration.password)
                passwordField.submit()

                wait.until(elementToBeClickable(By.name("avatar_submit")))
                driver.findElement(By.linkText("SHOWS")).click()

                val videosSelector = By.cssSelector(".type-post.status-publish.post_format-post-format-video")
                wait.until(elementToBeClickable(videosSelector))

                val videoElements = driver.findElements(videosSelector).filterNotNull()
                videoElements.forEach {
                    driver.updateVideo(it, wait, configuration)
                }

                successiveTimeouts = 0
            } catch (e: Exception) {
                processException(e, driver)
            } finally {
                driver.quit()
            }
        }
    }

    private fun FirefoxDriver.updateVideo(element: WebElement, wait: WebDriverWait, configuration: TabletopTacticsConfiguration) {
        val details = element.findElement(By.className("qt-details"))
        val dateText = Jsoup.parse(details.getDomProperty("outerHTML").orEmpty().trim())
            .select("body > ${details.tagName}").textNodes()
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .joinToString(separator = "")
        val date = LocalDate.parse(dateText.trim(), DATE_FORMATTER)
        val name = element.findElement(By.cssSelector(".qt-title a")).text.trim()
        if (configuration.videos.any { it.name.equals(name, ignoreCase = true) && it.date == date }) {
            // we already imported this video, no need to process it again
            return
        }

        val background = try {
            // it can happen that videos do not contain a background right after being uploaded
            element.findElement(By.className("qt-header-bg"))
        } catch (e: Exception) {
            log.info(e.message, e)
            return
        }
        val imageUrl = URI.create(background.getDomAttribute("data-bgimage")!!)

        val originalTab = windowHandle

        // load video page url in new tab
        val videoPageUrl = background.getDomAttribute("href")!!
        switchTo().newWindow(WindowType.TAB)

        try {
            try {
                // loading errors, it will work next time
                get(videoPageUrl)
            } catch (e: TimeoutException) {
                log.trace(e.message, e)
                return
            }

            wait.until(elementToBeClickable(By.id("qtcontents")))

            val videoUrl = try {
                getYoutubeUrl()
                    ?: getTTUrl(wait)
                    ?: error("could not find url for video named \"$name\"")
            } catch (e: TimeoutException) {
                log.trace(e.message, e)
                return
            }

            val existingVideo = configuration.videos.find {
                (it.name.equals(name, ignoreCase = true) || it.url == videoUrl) && it.date == date
            }
            if (existingVideo == null) {
                val video = TabletopTacticsVideo(0, name, date, videoUrl, imageUrl, configuration)
                configuration.videos += video
            } else {
                existingVideo.name = name
                existingVideo.url = videoUrl
                existingVideo.thumbnail = imageUrl
            }
        } finally {
            close()
            switchTo().window(originalTab)
        }
    }

    /**
     * Detects WordPress' maintenance page (rendered by `wp_die`): `<body id="error-page">` with `<title>Maintenance</title>`.
     * Other `wp_die` error pages share the body id but have a different title and are still treated as errors.
     */
    private fun WebDriver.isMaintenancePage(): Boolean = runCatching {
        findElements(By.cssSelector("body#error-page")).isNotEmpty() &&
            title.orEmpty().trim().equals("Maintenance", ignoreCase = true)
    }.getOrDefault(false) // the page may still be loading, so just try again on the next poll

    private fun WebDriver.getYoutubeUrl(): URI? {
        val uri = findElements(By.cssSelector(".perfmatters-lazy-video, .perfmatters-lazy-youtube"))
            .firstOrNull()
            ?.getDomAttribute("data-src")
            ?.runCatching(URI::create)
            ?.getOrNull()
        return uri ?: getYoutubeFallbackUrl()
    }

    private fun WebDriver.getYoutubeFallbackUrl(): URI? {
        return findElements(By.cssSelector("#qtcontents .qt-the-content > p"))
            .firstOrNull()
            ?.let { p ->
                val url = p.text
                    .takeUnless { it.isBlank() }
                    ?.runCatching(URI::create)
                    ?.getOrNull()
                if (url != null) {
                    return@let url
                }

                p.findElements(By.cssSelector("iframe.youtube-player")).firstOrNull()
                    ?.getDomAttribute("src")
                    ?.runCatching(URI::create)
                    ?.getOrNull()
            }
    }

    private fun RemoteWebDriver.getTTUrl(wait: Wait<WebDriver>): URI? {
        val ttcdnId = "ttcdn"
        val videoTagName = "video"

        val anySelector = By.cssSelector("#$ttcdnId, $videoTagName")
        val element = runCatching { wait.until { findElements(anySelector).firstOrNull() } }
            .getOrNull() ?: return null

        if (element.getDomAttribute("id") == ttcdnId) {
            switchTo().frame(element)
        }

        val playerSelector = By.tagName(videoTagName)
        val source = wait.until(elementToBeClickable(playerSelector)).findElement(By.tagName("source")).getDomAttribute("src")
        return if (source.isNullOrBlank()) null else URI.create(source)
    }

    private fun processException(e: Exception, driver: FirefoxDriver) {
        if (e.message?.startsWith("Reached error page: about:neterror") == true) {
            // ignore
        } else {
            @Suppress("InstanceOfCheckForException")
            if (e is TimeoutException) {
                if (successiveTimeouts <= 1) {
                    successiveTimeouts++
                    log.trace(e.message, e)
                    return
                }
            } else {
                successiveTimeouts = 0
            }

            val now = LocalDateTime.now().format(FILE_DATE_FORMATTER)
            try {
                val screenshot = driver.getFullPageScreenshotAs(OutputType.FILE)
                screenshot.copyTo(File("tabletop-tactics-$now-screenshot.png"))
                screenshot.delete()
            } catch (e: Exception) {
                log.error("error creating screenshot", e)
            }
            try {
                val pageSourceFile = File("tabletop-tactics-$now-page-source.html")
                driver.pageSource?.let(pageSourceFile::writeText)
            } catch (e: Exception) {
                log.error("error creating page source file", e)
            }
            throw e
        }
    }

    companion object {
        val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendText(ChronoField.MONTH_OF_YEAR)
            .appendLiteral(" ")
            .appendValue(ChronoField.DAY_OF_MONTH)
            .appendLiteral(", ")
            .appendValue(ChronoField.YEAR)
            .toFormatter(Locale.UK)
        private val FILE_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmssSSS")
    }
}
