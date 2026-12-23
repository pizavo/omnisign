package cz.pizavo.omnisign

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Verifies the levels the server's `logback.xml` gives HttpClient's header and wire loggers, which
 * write every request header at DEBUG, the `Proxy-Authorization` header with the outbound proxy's
 * credentials among them.
 */
class ServerLogbackTest : FunSpec({

	/** HttpClient's loggers that write credentials at DEBUG: every request header, and a `Negotiate` token. */
	val headerLoggers = listOf(
		"org.apache.hc.client5.http.headers",
		"org.apache.hc.client5.http.wire",
		"org.apache.hc.client5.http.impl.auth.GGSSchemeBase",
	)

	/** Return the loggers the server's `logback.xml` gives a level, mapped to that level. */
	fun configuredLevels(): Map<String, Level> {
		val factory = DocumentBuilderFactory.newInstance()
		factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
		val document = ServerLogbackTest::class.java.getResourceAsStream("/logback.xml").shouldNotBeNull().use {
			factory.newDocumentBuilder().parse(it)
		}
		val loggers = document.getElementsByTagName("logger")
		return (0 until loggers.length).map { loggers.item(it) as Element }
			.filter { it.hasAttribute("level") }
			.associate { it.getAttribute("name") to Level.toLevel(it.getAttribute("level")) }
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
