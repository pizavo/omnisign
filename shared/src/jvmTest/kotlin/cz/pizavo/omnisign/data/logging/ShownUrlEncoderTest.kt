package cz.pizavo.omnisign.data.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.core.OutputStreamAppender
import com.sun.net.httpserver.HttpServer
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader
import eu.europa.esig.dss.service.http.commons.FileCacheDataLoader
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.charset.Charset

/**
 * Verifies that [ShownUrlEncoder] writes a line and its stack trace without the credentials in their URLs, also
 * those that DSS and HttpClient log while they download a list from a local server, and every other line as
 * Logback's own encoder does.
 */
class ShownUrlEncoderTest : FunSpec({

	/** This encoder, started in [context] with [pattern], for lines in [charset] or, without one, in the default. */
	fun <T : PatternLayoutEncoder> T.started(
		context: LoggerContext,
		pattern: String,
		charset: Charset? = null,
	): T = apply {
		this.context = context
		this.pattern = pattern
		this.charset = charset
		start()
	}

	/** An event of [context] with [message], its [arguments] and [thrown]. */
	fun event(
		context: LoggerContext,
		message: String,
		vararg arguments: Any,
		thrown: Throwable? = null,
	): ILoggingEvent =
		LoggingEvent("", context.getLogger("test"), Level.WARN, message, thrown, arguments)

	test("the message and every message of the stack trace are written without the credentials of their URLs") {
		val context = LoggerContext()
		val encoder = ShownUrlEncoder().started(context, "%-5level %logger - %msg%n", Charsets.UTF_8)
		val cause = IllegalStateException("No answer from https://user:secret@tl.example.org/list.xml")
		cause.addSuppressed(IllegalArgumentException("From https://tl.example.org/list.xml?key=secret"))
		val thrown = RuntimeException("Unable to load [https://tl.example.org/list.xml?key=secret]", cause)

		val url = "https://user:secret@tl.example.org/list.xml"

		val written = encoder.encode(event(context, "Cannot obtain data using '{}'", url, thrown = thrown))!!
			.decodeToString()

		written shouldNotContain "secret"
		written.lines().first() shouldBe "WARN  test - Cannot obtain data using 'https://...@tl.example.org/list.xml'"
		written shouldContain "RuntimeException: Unable to load [https://tl.example.org/list.xml?...]"
		written shouldContain "IllegalStateException: No answer from https://...@tl.example.org/list.xml"
		written shouldContain "Suppressed: java.lang.IllegalArgumentException: From https://tl.example.org/list.xml?..."
	}

	test("a line without a URL is written as Logback's own encoder writes it, in its charset or the default") {
		val context = LoggerContext()
		val pattern = "%d{yyyy-MM-dd HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n"
		val event = event(context, "Příliš {} [kůň] {}", 1, thrown = IllegalStateException("žluťoučký"))
		listOf(Charsets.UTF_8, Charsets.UTF_16LE, null).forEach { charset ->
			ShownUrlEncoder().started(context, pattern, charset).encode(event) shouldBe
				PatternLayoutEncoder().started(context, pattern, charset).encode(event)
		}
		ShownUrlEncoder().started(context, "%msg", Charsets.UTF_16LE).encode(event(context, "ů")) shouldBe
			"ů".toByteArray(Charsets.UTF_16LE)
	}

	test("an encoder that has not started writes nothing, as Logback's own") {
		val event = event(LoggerContext(), "a line")
		PatternLayoutEncoder().encode(event) shouldBe null
		ShownUrlEncoder().encode(event) shouldBe null
	}

	test("what DSS and HttpClient log of a download at DEBUG is written without the credentials of its URL") {
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		server.createContext("/list.xml") { exchange ->
			val body = "a list".encodeToByteArray()
			exchange.sendResponseHeaders(200, body.size.toLong())
			exchange.responseBody.use { it.write(body) }
		}
		server.start()
		val host = "127.0.0.1:${server.address.port}"

		val context = LoggerFactory.getILoggerFactory() as LoggerContext
		val root = context.getLogger(Logger.ROOT_LOGGER_NAME)
		val libraries = listOf("eu.europa.esig", "org.apache").map(context::getLogger)
		val headersAndBodies = listOf("org.apache.hc.client5.http.headers", "org.apache.hc.client5.http.wire")
			.map(context::getLogger)
		val levels = (libraries + headersAndBodies).associateWith { it.level }
		val written = ByteArrayOutputStream()
		val appender = OutputStreamAppender<ILoggingEvent>().apply {
			this.context = context
			encoder = ShownUrlEncoder().started(context, "%level %logger{0} - %msg%n", Charsets.UTF_8)
			outputStream = written
			start()
		}
		root.addAppender(appender)
		try {
			libraries.forEach { it.level = Level.DEBUG }
			headersAndBodies.forEach { it.level = Level.INFO }
			val loader = FileCacheDataLoader(CommonsDataLoader()).apply { setFileCacheDirectory(tempdir()) }
			loader.getDocument("http://$host/list.xml?key=accesskey").openStream().use { it.readBytes() }
				.decodeToString() shouldBe "a list"
			val failure = shouldThrow<Exception> { loader.getDocument("http://listuser:listsecret@$host/list.xml") }
			failure.stackTraceToString() shouldContain "listsecret"
			LoggerFactory.getLogger("eu.europa.esig.test").error("The download failed", failure)
		} finally {
			root.detachAppender(appender)
			for ((logger, level) in levels) logger.level = level
			appender.stop()
			server.stop(0)
		}

		val text = written.toByteArray().decodeToString()
		text shouldContain "FileCacheDataLoader - There is no cached file for url 'http://$host/list.xml?...'"
		text shouldContain "FileCacheDataLoader - There is no cached file for url 'http://...@$host/list.xml'"
		Regex("FileCacheDataLoader - Cached file: .*/http___[.]{3}").containsMatchIn(text) shouldBe true
		text shouldContain "MainClientExec - "
		text shouldContain " executing GET /list.xml?..."
		text shouldContain "ERROR test - The download failed"
		for (secret in listOf("accesskey", "listuser", "listsecret")) text shouldNotContain secret
	}
})
