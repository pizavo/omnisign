package cz.pizavo.omnisign.ui.platform

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import cz.pizavo.omnisign.BuildConfig
import cz.pizavo.omnisign.data.repository.appConfigDirectory
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format.DateTimeFormat
import kotlinx.datetime.format.char
import kotlinx.datetime.toLocalDateTime
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Path
import java.util.Properties
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.inputStream
import kotlin.io.path.outputStream
import kotlin.time.Clock

private val logger = KotlinLogging.logger {}

private const val APP_LOGGER = "cz.pizavo.omnisign"
private const val PROPS_FILE = "support.properties"
private const val KEY_DEBUG = "debug"
private const val KEY_EXTENDED = "extended"

/** Formats the local date and time in the name suggested for a support archive, such as `20261211-093000`. */
private val ARCHIVE_STAMP: DateTimeFormat<LocalDateTime> = LocalDateTime.Format {
    date(LocalDate.Formats.ISO_BASIC)
    char('-')
    hour()
    minute()
    second()
}

/**
 * Third-party logger names lowered to DEBUG when extended logging is on, mapped
 * to the baseline level they are restored to (their explicit level in
 * `logback.xml`). A logger below them that `logback.xml` gives a level of its
 * own, such as PDFBox's parser, is listed too, since that level would otherwise
 * keep it at its baseline. The `eu.europa.esig.dss.tsl.*` loggers keep their own
 * explicit ERROR level and are intentionally never touched here, so the
 * trusted-list firehose stays suppressed even with extended logging enabled.
 * HttpClient's `org.apache.hc.client5.http.headers` and
 * `org.apache.hc.client5.http.wire` loggers keep their explicit INFO level the
 * same way: at DEBUG they write every request header, a timestamp server's
 * `Authorization: Basic` credentials included, into the log that **Export logs**
 * packages. So does `org.apache.hc.client5.http.impl.auth.GGSSchemeBase`, which
 * writes the Kerberos token of a proxy's `Negotiate` challenge. `internal` for
 * unit testing.
 */
internal val LIBRARY_BASELINE: Map<String, Level> = mapOf(
    "eu.europa.esig" to Level.ERROR,
    "org.apache" to Level.WARN,
    "org.apache.pdfbox.pdfparser" to Level.ERROR,
)

/**
 * Resolved log directory, sourced from the `omnisign.log.dir` system property
 * that the desktop entry point sets before Logback initializes (the same value
 * Logback's file appender writes to). `null` when the property is absent, e.g.
 * under tests or any non-desktop launch.
 */
private fun logDir(): File? =
    System.getProperty("omnisign.log.dir")?.takeIf { it.isNotBlank() }?.let { File(it) }

/**
 * Path of the persisted Support preferences file, in the configuration directory
 * [appConfigDirectory] resolves for the other OmniSign preference stores too.
 */
private val propsPath: Path by lazy { appConfigDirectory().resolve(PROPS_FILE) }

/**
 * Loads the Support preferences from [path], returning empty defaults on any
 * failure or when the file does not exist yet. `internal` so it can be unit
 * tested against a temporary path.
 */
internal fun loadSupportProps(path: Path): Properties {
    val props = Properties()
    return try {
        if (path.exists()) path.inputStream().use { props.load(it) }
        props
    } catch (e: Exception) {
        logger.warn(e) { "Failed to load support preferences from $path" }
        props
    }
}

/**
 * Reads a single boolean flag from the Support preferences at [path].
 * `internal` for unit testing.
 */
internal fun readSupportFlag(path: Path, key: String): Boolean =
    loadSupportProps(path).getProperty(key)?.toBooleanStrictOrNull() == true

/**
 * Writes a single boolean flag to the Support preferences at [path], preserving
 * any other stored keys. `internal` for unit testing.
 */
internal fun writeSupportFlag(path: Path, key: String, value: Boolean) {
    try {
        val props = loadSupportProps(path)
        props.setProperty(key, value.toString())
        path.parent?.createDirectories()
        path.outputStream().use { props.store(it, "OmniSign support preferences") }
    } catch (e: Exception) {
        logger.warn(e) { "Failed to save support preference '$key' to $path" }
    }
}

/**
 * Reads a persisted flag from the resolved [propsPath].
 */
private fun readFlag(key: String): Boolean = readSupportFlag(propsPath, key)

/**
 * Persists a flag to the resolved [propsPath].
 */
private fun writeFlag(key: String, value: Boolean) = writeSupportFlag(propsPath, key, value)

/**
 * The level the application logger should take: DEBUG when debug logging is on,
 * or `null` to inherit the WARN root when off. `internal` for unit testing.
 */
internal fun appLoggerLevel(debug: Boolean): Level? = if (debug) Level.DEBUG else null

/**
 * The level a library logger should take: DEBUG only when both debug and
 * extended logging are on, otherwise its [baseline]. `internal` for unit
 * testing.
 */
internal fun libraryLoggerLevel(debug: Boolean, extended: Boolean, baseline: Level): Level =
    if (debug && extended) Level.DEBUG else baseline

/**
 * Applies the resolved levels to [context], the running Logback context unless
 * given, using [appLoggerLevel] and [libraryLoggerLevel]. Any other logger
 * `logback.xml` gives a level of its own keeps that level. `internal` for unit
 * testing.
 */
internal fun applyLevels(
    debug: Boolean,
    extended: Boolean,
    context: LoggerContext? = LoggerFactory.getILoggerFactory() as? LoggerContext,
) {
    if (context == null) return
    context.getLogger(APP_LOGGER).level = appLoggerLevel(debug)
    for ((name, baseline) in LIBRARY_BASELINE) {
        context.getLogger(name).level = libraryLoggerLevel(debug, extended, baseline)
    }
}

/**
 * JVM implementation — support logging is available whenever the desktop entry
 * point has resolved a log directory.
 */
actual fun isSupportLogAvailable(): Boolean = logDir() != null

/**
 * JVM implementation — reveals the log directory in the OS file manager,
 * creating it if necessary (delegated to [openInFileExplorer]).
 */
actual fun openSupportLogDirectory(): Boolean {
    val path = logDir()?.absolutePath ?: return false
    return openInFileExplorer(path)
}

/**
 * JVM implementation — asks for a destination through the native save dialog first, and only then builds the
 * archive of [supportLogArchive] and writes it there, both on [Dispatchers.IO], so that the window keeps responding
 * and a dismissed dialog builds nothing. A failure to build or to write the archive is reported with why
 * ([SaveOutcome.Failed]), apart from a dismissed dialog ([SaveOutcome.Cancelled]).
 */
actual suspend fun exportSupportLogArchive(): SaveOutcome {
    val dir = logDir() ?: return SaveOutcome.Cancelled
    return exportSupportLogArchive(dir.toPath(), ::diagnosticsHeader) { chooseSaveDestination(it, "zip", null) }
}

/**
 * Export the logs in [dir] as [exportSupportLogArchive] does: ask [choose] for a destination, suggesting a name
 * stamped with the time, and only once it gives one build the archive of [supportLogArchive] with the diagnostics
 * of [header] and write it there, both on [Dispatchers.IO]. `internal` so that a spec can export without a dialog.
 *
 * @param dir The folder of the logs.
 * @param header Makes the diagnostics the archive opens with.
 * @param choose Asks for the destination, given the name to suggest, and returns its path, or `null` when the user
 *   picked none.
 * @return How the export ended.
 */
internal suspend fun exportSupportLogArchive(
    dir: Path,
    header: () -> String,
    choose: suspend (suggestedName: String) -> String?,
): SaveOutcome {
    val stamp = ARCHIVE_STAMP.format(localNow())
    return saveToChosenPath(choose = { choose("omnisign-logs-$stamp") }, context = Dispatchers.IO) {
        supportLogArchive(dir, header())
    }
}

/** The date and time now in the time zone of this machine. */
private fun localNow(): LocalDateTime = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())

/**
 * Builds the human-readable environment header embedded in the archive so a
 * report includes the app version and runtime without a separate round-trip.
 */
private fun diagnosticsHeader(): String = buildString {
    appendLine("OmniSign support diagnostics")
    appendLine("Generated: " + localNow())
    appendLine("App version: " + BuildConfig.VERSION)
    appendLine("OS: " + System.getProperty("os.name") + " " + System.getProperty("os.version") + " (" + System.getProperty("os.arch") + ")")
    appendLine("Java: " + System.getProperty("java.version") + " (" + System.getProperty("java.vendor") + ")")
    appendLine("Debug logging: " + isDebugLoggingEnabled())
    appendLine("Extended logging: " + isExtendedLoggingEnabled())
}

/**
 * JVM implementation — reads the persisted debug-logging flag.
 */
actual fun isDebugLoggingEnabled(): Boolean = readFlag(KEY_DEBUG)

/**
 * JVM implementation — persists the debug-logging flag and applies it live.
 */
actual fun setDebugLoggingEnabled(enabled: Boolean) {
    writeFlag(KEY_DEBUG, enabled)
    applyLevels(debug = enabled, extended = readFlag(KEY_EXTENDED))
}

/**
 * JVM implementation — reads the persisted extended-logging flag.
 */
actual fun isExtendedLoggingEnabled(): Boolean = readFlag(KEY_EXTENDED)

/**
 * JVM implementation — persists the extended-logging flag and applies it live
 * (only effective while debug logging is enabled).
 */
actual fun setExtendedLoggingEnabled(enabled: Boolean) {
    writeFlag(KEY_EXTENDED, enabled)
    applyLevels(debug = readFlag(KEY_DEBUG), extended = enabled)
}

/**
 * JVM implementation — applies both persisted flags to the running context.
 */
actual fun applyPersistedDebugLogging() {
    applyLevels(debug = readFlag(KEY_DEBUG), extended = readFlag(KEY_EXTENDED))
}
