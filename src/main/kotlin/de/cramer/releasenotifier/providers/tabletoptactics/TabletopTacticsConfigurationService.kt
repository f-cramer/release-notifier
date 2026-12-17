package de.cramer.releasenotifier.providers.tabletoptactics

import de.cramer.releasenotifier.providers.tabletoptactics.entities.TabletopTacticsConfiguration
import de.cramer.releasenotifier.providers.tabletoptactics.entities.TabletopTacticsVideo
import org.openqa.selenium.By
import org.openqa.selenium.OutputType
import org.openqa.selenium.TimeoutException
import org.openqa.selenium.WebDriver
import org.openqa.selenium.WebDriverException
import org.openqa.selenium.WebElement
import org.openqa.selenium.WindowType
import org.openqa.selenium.firefox.FirefoxDriver
import org.openqa.selenium.firefox.FirefoxOptions
import org.openqa.selenium.firefox.HasFullPageScreenshot
import org.openqa.selenium.remote.Augmenter
import org.openqa.selenium.remote.RemoteWebDriver
import org.openqa.selenium.support.ui.ExpectedCondition
import org.openqa.selenium.support.ui.ExpectedConditions
import org.openqa.selenium.support.ui.ExpectedConditions.elementToBeClickable
import org.openqa.selenium.support.ui.WebDriverWait
import org.slf4j.Logger
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

@Service
class TabletopTacticsConfigurationService(
    @Value($$"${selenium.firefox.binary-path:#{null}}") private val firefoxBinaryPath: String?,
    @Value($$"${selenium.remote-url:#{null}}") private val remoteUrl: URI?,
    // screenshots and page sources of failed runs are written here
    @Value($$"${tabletoptactics.error-directory:.}") private val errorDirectory: Path,
    private val log: Logger,
) {
    private val lock = ReentrantLock()
    private var successiveDriverCreationFailures = 0
    private var successiveTimeouts = 0

    fun update(configuration: TabletopTacticsConfiguration) {
        lock.withLock {
            val driver = try {
                createDriver().also {
                    successiveDriverCreationFailures = 0
                }
            } catch (e: WebDriverException) {
                // the driver may be missing locally or the remote browser may be restarting, so only fail on repeated errors
                successiveDriverCreationFailures++
                if (successiveDriverCreationFailures >= 2) throw e else return
            }

            try {
                val wait = WebDriverWait(driver, Duration.ofMinutes(1))

                driver.get("https://tabletoptactics.tv/login/")
                val loginFormReady = elementToBeClickable(By.cssSelector("#loginform #user_login"))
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

                wait.until(ExpectedConditions.presenceOfElementLocated(By.cssSelector("body.logged-in")))
                driver.get("https://tabletoptactics.tv/shows/")

                // the featured hero above the list repeats the newest video with a different markup (e.g. without title)
                val videosSelector = By.cssSelector(".tt-shows-loop .type-post.status-publish.post_format-post-format-video")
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

    /**
     * Uses the remote browser at [remoteUrl] (e.g. a Selenium Grid running in a container) if it is configured and a local
     * Firefox otherwise. The remote driver is augmented so that it supports full page screenshots like the local one.
     */
    private fun createDriver(): RemoteWebDriver {
        val options = FirefoxOptions().apply {
            firefoxBinaryPath?.let { setBinary(it) }
            addArguments("-headless")
        }
        return if (remoteUrl == null) {
            FirefoxDriver(options)
        } else {
            // the augmented driver is a generated subclass of the given one
            Augmenter().augment(RemoteWebDriver(remoteUrl.toURL(), options)) as RemoteWebDriver
        }
    }

    private fun RemoteWebDriver.updateVideo(element: WebElement, wait: WebDriverWait, configuration: TabletopTacticsConfiguration) {
        val titleLink = element.findElement(By.cssSelector(".wp-block-post-title a"))
        val name = titleLink.text.trim()
        val videoPageUrl = titleLink.getDomAttribute("href")!!
        // the date shown in the list is broken (it's the same for every video), so use the one from the permalink
        val date = getDateFromVideoPageUrl(videoPageUrl)
        if (configuration.videos.any { it.name.equals(name, ignoreCase = true) && it.date == date }) {
            // we already imported this video, no need to process it again
            return
        }

        val image = try {
            // it can happen that videos do not contain an image right after being uploaded
            element.findElement(By.cssSelector("figure.wp-block-post-featured-image img"))
        } catch (e: Exception) {
            log.info(e.message, e)
            return
        }
        val imageUrl = URI.create(image.getDomAttribute("src")!!)

        val originalTab = windowHandle

        // load video page url in new tab
        switchTo().newWindow(WindowType.TAB)

        try {
            try {
                // loading errors, it will work next time
                get(videoPageUrl)
            } catch (e: TimeoutException) {
                log.trace(e.message, e)
                return
            }

            val videoUrl = getVideoUrl(wait)
            if (videoUrl == null) {
                // it can happen that videos do not have a source right after being uploaded
                log.info("could not find url for video named \"{}\"", name)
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

    /**
     * The video page's player is rendered by the `<tt-comments>` element (inside shadow roots, and the HLS source is only
     * set as a property), so read the video it loaded from its API instead: `type` is either `freeview` (YouTube, with
     * `youtube_id`) or `on_demand` (HLS stream, with `src`).
     */
    private fun RemoteWebDriver.getVideoUrl(wait: WebDriverWait): URI? {
        val video = wait.until { executeScript(GET_VIDEO_SCRIPT) as? Map<*, *> }
        val youtubeId = (video["youtubeId"] as? String)?.takeUnless { it.isBlank() }
        val src = (video["src"] as? String)?.takeUnless { it.isBlank() }
        return when {
            video["type"] == "freeview" && youtubeId != null -> URI.create("https://www.youtube.com/embed/$youtubeId")
            src != null -> URI.create(src)
            else -> null
        }
    }

    private fun processException(e: Exception, driver: RemoteWebDriver) {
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
                errorDirectory.createDirectories()
            } catch (e: Exception) {
                log.error("error creating directory for error files", e)
            }
            try {
                val screenshot = (driver as? HasFullPageScreenshot)?.getFullPageScreenshotAs(OutputType.FILE)
                    ?: driver.getScreenshotAs(OutputType.FILE)
                screenshot.copyTo(errorDirectory.resolve("tabletop-tactics-$now-screenshot.png").toFile())
                screenshot.delete()
            } catch (e: Exception) {
                log.error("error creating screenshot", e)
            }
            try {
                errorDirectory.resolve("tabletop-tactics-$now-page-source.html").writeText(driver.pageSource.orEmpty())
            } catch (e: Exception) {
                log.error("error creating page source file", e)
            }
            throw e
        }
    }

    /**
     * Video pages use WordPress' date based permalinks, e.g. `https://tabletoptactics.tv/2026/12/15/some-video/`.
     */
    private fun getDateFromVideoPageUrl(url: String): LocalDate {
        val (year, month, day) = PERMALINK_DATE_REGEX.find(URI.create(url).path)?.destructured
            ?: error("could not find date in video page url \"$url\"")
        return LocalDate.of(year.toInt(), month.toInt(), day.toInt())
    }

    companion object {
        private val PERMALINK_DATE_REGEX = Regex("""^/(\d{4})/(\d{2})/(\d{2})/""")
        private val FILE_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmssSSS")

        // returns null until <tt-comments> has loaded the video, so it can be polled
        private val GET_VIDEO_SCRIPT = """
            const video = document.querySelector('tt-comments')?.video;
            return video ? { type: video.type, src: video.src, youtubeId: video.youtube_id } : null;
        """.trimIndent()
    }
}
