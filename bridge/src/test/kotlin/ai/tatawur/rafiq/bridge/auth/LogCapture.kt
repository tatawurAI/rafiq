package ai.tatawur.rafiq.bridge.auth

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/**
 * Every line the bridge logs while it is open, at every level, with any exception's message and stack trace, so a
 * test can prove a secret never reached one.
 */
internal class LogCapture : AutoCloseable {
    private val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    private val previousLevel = root.level
    private val appender = ListAppender<ILoggingEvent>().apply { start() }

    init {
        root.level = Level.TRACE
        root.addAppender(appender)
    }

    /** All captured text, one entry per log line. */
    fun text(): List<String> =
        appender.list.toList().map { event ->
            event.formattedMessage + (event.throwableProxy?.let { "\n" + ThrowableProxyUtil.asString(it) } ?: "")
        }

    override fun close() {
        root.detachAppender(appender)
        root.level = previousLevel
    }
}
