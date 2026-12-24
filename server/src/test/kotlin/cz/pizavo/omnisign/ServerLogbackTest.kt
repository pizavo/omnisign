package cz.pizavo.omnisign

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.LoggingEvent
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.time.Instant

/**
 * Verifies the levels the server's `logback.xml` gives HttpClient's header and wire loggers, which
 * write every request header at DEBUG, the `Proxy-Authorization` header with the outbound proxy's
 * credentials among them, and the year that file writes in the date of a line.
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
