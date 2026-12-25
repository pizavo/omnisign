package cz.pizavo.omnisign

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.core.OutputStreamAppender
import ch.qos.logback.core.status.Status
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.InputStream
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.time.Instant

/**
 * Verifies the levels the server's `logback.xml` gives HttpClient's header and wire loggers, which
 * write every request header at DEBUG, the `Proxy-Authorization` header with the outbound proxy's
 * credentials among them, the year that file writes in the date of a line, and that it writes no
 * credentials of a URL, while an operator's own file that names Logback's encoder keeps working.
 */
class ServerLogbackTest : FunSpec({

	/** HttpClient's loggers that write credentials at DEBUG: every request header, and a `Negotiate` token. */
	val headerLoggers = listOf(
		"org.apache.hc.client5.http.headers",
		"org.apache.hc.client5.http.wire",
		"org.apache.hc.client5.http.impl.auth.GGSSchemeBase",
	)

	/** Return the server's `logback.xml`. */
	fun configuration(): Document {
		val factory = DocumentBuilderFactory.newInstance()
		factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
		return ServerLogbackTest::class.java.getResourceAsStream("/logback.xml").shouldNotBeNull().use {
			factory.newDocumentBuilder().parse(it)
		}
	}

	/** Return the loggers the server's `logback.xml` gives a level, mapped to that level. */
	fun configuredLevels(): Map<String, Level> {
		val loggers = configuration().getElementsByTagName("logger")
		return (0 until loggers.length).map { loggers.item(it) as Element }
			.filter { it.hasAttribute("level") }
			.associate { it.getAttribute("name") to Level.toLevel(it.getAttribute("level")) }
	}

	/** Return a context set up by [file], a `logback.xml`, as Logback sets itself up at the start. */
	fun contextOf(file: InputStream): LoggerContext = LoggerContext().also { context ->
		file.use { JoranConfigurator().apply { this.context = context }.doConfigure(it) }
	}

	/** Return the appenders of the root logger of this context. */
	fun LoggerContext.appenders(): List<OutputStreamAppender<ILoggingEvent>> =
		getLogger(Logger.ROOT_LOGGER_NAME).iteratorForAppenders().asSequence()
			.map { it as OutputStreamAppender<ILoggingEvent> }.toList()

	/** Return the date at the start of a line the server writes at noon UTC on [day]. */
	fun dateOfLine(day: String): String {
		val context = LoggerContext()
		val layout = PatternLayout()
		layout.context = context
		layout.pattern = configuration().getElementsByTagName("pattern").item(0).shouldNotBeNull().textContent
		layout.start()
		val event = LoggingEvent("", context.getLogger("test"), Level.INFO, "a line", null, null)
		event.timeStamp = Instant.parse("${day}T12:00:00Z").toEpochMilliseconds()
		return layout.doLayout(event).substringBefore(' ')
	}

	test("a line has the year of the calendar on the days around New Year, wherever the server runs") {
		val days = listOf("2026-12-26", "2026-12-27", "2026-12-31", "2027-01-01", "2027-01-03", "2027-01-04")
		val previous = Locale.getDefault()
		try {
			for (locale in listOf(Locale.US, Locale.ROOT, Locale.forLanguageTag("cs-CZ"))) {
				Locale.setDefault(locale)
				days.map(::dateOfLine) shouldBe days
			}
		} finally {
			Locale.setDefault(previous)
		}
	}

	test("every appender of logback.xml starts and writes no credentials of a URL") {
		val context = contextOf(ServerLogbackTest::class.java.getResourceAsStream("/logback.xml").shouldNotBeNull())
		val url = "https://user:secret@tl.example.org/list.xml?key=secret"
		val event = LoggingEvent(
			"",
			context.getLogger("a.library"),
			Level.WARN,
			"Cannot obtain data using '{}'",
			IllegalStateException("No answer from $url"),
			arrayOf(url),
		)

		context.statusManager.copyOfStatusList.filter { it.level >= Status.WARN }.shouldBeEmpty()
		context.appenders().map { it.name to it.isStarted } shouldBe listOf("STDOUT" to true)
		val text = context.appenders().single().encoder.encode(event).decodeToString()
		text.lines().first() shouldEndWith
			"WARN  a.library - Cannot obtain data using 'https://...@tl.example.org/list.xml?...'"
		text shouldContain "IllegalStateException: No answer from https://...@tl.example.org/list.xml?..."
		text shouldNotContain "secret"
		context.stop()
	}

	test("a file that names no encoder class, as one from before, still gets Logback's own") {
		val named = """ class="cz.pizavo.omnisign.data.logging.ShownUrlEncoder""""
		val current = ServerLogbackTest::class.java.getResource("/logback.xml").shouldNotBeNull().readText()
		current shouldContain "<encoder$named>"

		val context = contextOf(current.replace(named, "").byteInputStream())

		context.statusManager.copyOfStatusList.filter { it.level >= Status.WARN }.shouldBeEmpty()
		context.appenders().map { it.encoder::class } shouldBe listOf(PatternLayoutEncoder::class)
		context.stop()
	}

	test("HttpClient's header and wire loggers stay at INFO when the root level is lowered to DEBUG") {
		val configured = configuredLevels()
		val context = LoggerContext()
		for ((name, level) in configured) context.getLogger(name).level = level
		context.getLogger(Logger.ROOT_LOGGER_NAME).level = Level.DEBUG

		for (name in headerLoggers) {
			configured[name] shouldBe Level.INFO
			context.getLogger(name).isDebugEnabled shouldBe false
		}
		context.getLogger("org.apache.hc.client5.http.impl.classic.InternalHttpClient").isDebugEnabled shouldBe true
	}
})
