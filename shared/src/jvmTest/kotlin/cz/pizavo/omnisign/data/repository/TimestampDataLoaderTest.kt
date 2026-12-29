package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.TimestampFailureKind
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.Sensitive
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldNotBeInstanceOf
import io.mockk.mockk
import org.bouncycastle.asn1.DERUTF8String
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Verifies that a timestamp request which fails names its server without the credentials in the server's URL,
 * wherever the exception shows it: in its message, in the message of a cause and so in the stack trace a server
 * logs. [TspErrorDetector] still tells from it whose failure it was and whether the server was reached. The
 * exception of a server whose URL holds none is the one DSS raised. The request itself goes to the whole URL.
 * A reply made to be slow to read ends the operation.
 *
 * The timestamp server is an HTTP server on the loopback interface, which refuses every request, those to `/reply`
 * with a timestamp reply and those to `/busy` because it has no time for an hour, except those to `/accents`, or a
 * port of that interface on which nothing listens.
 */
class TimestampDataLoaderTest : FunSpec({

	val asked = CopyOnWriteArrayList<String>()
	val accents = DERUTF8String("a" + "\u0301".repeat(1_000)).encoded
	val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		createContext("/") { exchange ->
			asked += "${exchange.requestURI}"
			exchange.sendResponseHeaders(403, -1)
			exchange.close()
		}
		createContext("/reply") { exchange ->
			asked += "${exchange.requestURI}"
			exchange.responseHeaders.set("Content-Type", "application/timestamp-reply")
			exchange.sendResponseHeaders(400, 5)
			exchange.responseBody.use { it.write("reply".toByteArray()) }
		}
		createContext("/busy") { exchange ->
			exchange.responseHeaders.set("Retry-After", "3600")
			exchange.sendResponseHeaders(503, -1)
			exchange.close()
		}
		createContext("/accents") { exchange ->
			exchange.sendResponseHeaders(200, accents.size.toLong())
			exchange.responseBody.use { it.write(accents) }
		}
		start()
	}
	val refusing = "127.0.0.1:${server.address.port}"
	val closed = ServerSocket(0).use { "127.0.0.1:${it.localPort}" }
	afterSpec { server.stop(0) }

	val detector = TspErrorDetector()

	/** The exception the request for one timestamp from the server at [url] ends in. */
	fun failureOf(url: String): DSSExternalResourceException = shouldThrow {
		DssServiceFactory(mockk()).buildTspSource(TimestampServerConfig(url = url))
			.getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32))
	}

	/** Check that nothing [failure] shows, its causes included, holds a part of the test URLs that is secret. */
	fun shouldHideSecrets(failure: Throwable) {
		val shown = failure.stackTraceToString()
		listOf("secret", "token", "user:", "#x").forEach { shown shouldNotContain it }
	}

	test("a request the server refuses or that never reaches it fails without the credentials of the URL") {
		mapOf(
			"http://user:secret@$refusing/path?key=token#x" to "http://...@$refusing/path?...",
			"http://$refusing/path?key=token#x" to "http://$refusing/path?...",
			"http://user:secret@$closed/path?key=token#x" to "http://...@$closed/path?...",
			"https://$closed/path?key=token#x" to "https://$closed/path?...",
			"http://$closed/token==@tsa.example.org/path" to "http://...",
		).forEach { (url, shown) ->
			withClue(url) {
				val failure = failureOf(url)

				failure.message.shouldNotBeNull() shouldContain "Unable to process POST call for url [$shown"
				failure.cause.shouldBeNull()
				shouldHideSecrets(failure)
			}
		}
	}

	test("the failure still tells whether the server answered or could not be reached") {
		val refusedUrl = "http://$refusing/path?key=token"
		val unreachableUrl = "http://$closed/path?key=token"
		val refused = failureOf(refusedUrl)
		val unreachable = failureOf(unreachableUrl)

		listOf(refused, RuntimeException("wrapped", refused)).forEach { failure ->
			detector.isTimestampRequestFailure(failure, refusedUrl) shouldBe true
			detector.isServerUnreachable(failure, refusedUrl) shouldBe false
			detector.classify(failure, refusedUrl) shouldBe TimestampFailureKind.REJECTED
		}
		refused.message.shouldNotBeNull() shouldContain "403"
		listOf(unreachable, RuntimeException("wrapped", unreachable)).forEach { failure ->
			detector.isTimestampRequestFailure(failure, unreachableUrl) shouldBe true
			detector.classify(failure, unreachableUrl) shouldBe TimestampFailureKind.UNREACHABLE
			detector.userMessage(failure, unreachableUrl) shouldBe
				LocalizableText.of(MessageKey.TIMESTAMP_SERVER_UNREACHABLE, "http://$closed/path?...")
		}
	}

	test("the failure still tells that the server has no time, and until when") {
		val url = "http://$refusing/busy?key=token"
		val busy = failureOf(url)

		shouldHideSecrets(busy)
		listOf(busy, RuntimeException("wrapped", busy)).forEach { failure ->
			detector.isServerUnreachable(failure, url) shouldBe false
			detector.classify(failure, url) shouldBe TimestampFailureKind.BUSY
			val message = detector.userMessage(failure, url)
			message.key shouldBe MessageKey.TIMESTAMP_SERVER_BUSY_UNTIL
			message.args.first() shouldBe "http://$refusing/busy?..."
		}
	}

	test("a timestamp reply sent with an HTTP error status is handed on, whatever the URL holds") {
		val loader = TimestampDataLoader(ProxyLoginGuard())

		listOf("http://$refusing/reply", "http://$refusing/reply?key=token").forEach { url ->
			loader.post(url, ByteArray(32)).decodeToString() shouldBe "reply"
		}
	}

	test("a reply that takes longer to read than the document may ends the operation") {
		val url = "http://$refusing/accents"
		val source = DssServiceFactory(mockk()).buildTspSource(TimestampServerConfig(url = url))

		/** What [ask] gives with [left] before the time is used up. */
		fun <T> with(left: Duration, ask: () -> T): T =
			DocumentWork(DocumentWorkLimits(left), WorkClock()).run(ask)

		with(left = 11.milliseconds) {
			TimestampDataLoader(ProxyLoginGuard()).post(url, ByteArray(32))
		} shouldBe accents
		shouldThrow<DocumentTooCostlyError> {
			with(left = 10.milliseconds) { source.getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32)) }
		}
	}

	test("the server is asked for the whole of its address, the query included") {
		asked.clear()

		failureOf("http://$refusing/path?key=token&policy=1.2.3")
		TimestampDataLoader(ProxyLoginGuard()).post("http://$refusing/reply?key=token", ByteArray(32))

		asked shouldBe listOf("/path?key=token&policy=1.2.3", "/reply?key=token")
	}

	test("the failure of a server whose URL holds no credentials is the one DSS raised") {
		val failure = failureOf("http://$closed/path")

		failure.shouldNotBeInstanceOf<TimestampRequestException>()
		failure.message.shouldNotBeNull() shouldContain "Unable to process POST call for url [http://$closed/path]"
		failure.cause.shouldNotBeNull()
		failure.transportFailure() shouldBe TransportFailure.SERVER_UNREACHABLE
	}

	test("a URL that is no URI fails without its credentials too, and as it is when it holds none") {
		/** The exception that building the source of the server at [url], which asks for a login, ends in. */
		fun failureOfBuilding(url: String): Exception = shouldThrow<Exception> {
			DssServiceFactory(mockk()).buildTspSource(
				TimestampServerConfig(url = url, username = "alice", runtimePassword = Sensitive("given"))
			)
		}
		val url = "https://user:secret^@tsa.example.org/path?key=token#x"

		val hidden = failureOfBuilding(url)
		val plain = failureOfBuilding("https://tsa.example.org/pa^th")

		hidden.message.shouldNotBeNull() shouldContain "https://...@tsa.example.org/path?..."
		shouldHideSecrets(hidden)
		detector.isTimestampRequestFailure(hidden, url) shouldBe true
		detector.classify(hidden, url) shouldBe TimestampFailureKind.REJECTED
		plain.shouldNotBeInstanceOf<TimestampRequestException>()
		plain.message.shouldNotBeNull() shouldContain "https://tsa.example.org/pa^th"
	}
})
