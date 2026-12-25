package cz.pizavo.omnisign.cli

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.FileAppender
import cz.pizavo.omnisign.data.logging.ShownUrlEncoder
import org.slf4j.LoggerFactory

/** Name of the Logback appender added by [attachLogFileAppender]. */
internal const val CliLogFileAppenderName = "omnisign-cli-file"

/** Encoder pattern mirroring the desktop file log for cross-surface consistency. */
private const val CliLogFilePattern = "%d{yyyy-MM-dd HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n"

/**
 * Attaches a [FileAppender] to the Logback root logger so the current CLI
 * invocation's log is also written to [path], in addition to stderr.
 *
 * The file is opened in append mode (repeated runs accumulate), and missing
 * parent directories are created by the appender. It inherits the root level, so it
 * captures INFO output when `--verbose` has lowered the root level to INFO, and
 * DEBUG output only when `--debug` or `--debug-extended` has lowered it to DEBUG.
 * Like stderr, it gets each line without the credentials in its URLs ([ShownUrlEncoder]).
 *
 * @param path Destination log file path (relative paths resolve against the
 *   working directory).
 * @return `true` if the appender started and the file is being written;
 *   `false` if Logback is not the active binding or the file could not be
 *   opened — stderr logging is unaffected either way, so the caller should
 *   merely warn the user.
 */
internal fun attachLogFileAppender(path: String): Boolean {
    val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return false

    val patternEncoder = ShownUrlEncoder().apply {
        this.context = context
        pattern = CliLogFilePattern
        start()
    }
    val appender = FileAppender<ILoggingEvent>().apply {
        this.context = context
        name = CliLogFileAppenderName
        file = path
        isAppend = true
        encoder = patternEncoder
        start()
    }
    if (!appender.isStarted) return false

    val root = context.getLogger(Logger.ROOT_LOGGER_NAME)
    root.addAppender(appender)
    return true
}
