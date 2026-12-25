package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.AnswerDelivery
import cz.pizavo.omnisign.api.Http2TestClient
import cz.pizavo.omnisign.api.tlsSocket
import cz.pizavo.omnisign.api.withTlsTestServer
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.server.application.Application
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeByteArray
import io.netty.handler.codec.http2.Http2Error
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Verifies on Netty with TLS, over HTTP/2 and over HTTP/1.1, that [configureUnreadAnswers] gives up an answer whose
 * client does not take it, that a client which is only slow gets all of its answer even when that takes longer than
 * the patience, and that [AnswerDelivery] says when an answer is over.
 */
class UnreadAnswersTest : FunSpec({

	val timeout = 30.seconds
	val patience = 3.seconds

	/** The ends of the answers of the routes, in the order the requests came. */
	val answers = CopyOnWriteArrayList<Job>()

	/** Opened by the test to let the route `/streamed` finish its answer. */
	var mayEnd = CompletableDeferred<Unit>()

	beforeTest {
		answers.clear()
		mayEnd = CompletableDeferred()
	}

	/**
	 * The two plugins as the server installs them, but for the [limit] of an answer's pieces, and routes with a large
	 * answer, one that is streamed and a small one.
	 */
	fun Application.answersApp(limit: Duration = patience) {
		configureUnreadAnswers(limit)
		configureUnreadBodies()
		routing {
			post("/large/{size}") {
				answers += AnswerDelivery.of(call)!!.ended
				call.respondBytes(ByteArray(call.parameters["size"]!!.toInt()) { it.toByte() })
			}
			post("/streamed") {
				answers += AnswerDelivery.of(call)!!.ended
				call.respondBytesWriter {
					writeByteArray("begin".encodeToByteArray())
					flush()
					mayEnd.await()
				}
			}
			post("/small") { call.respondText("small") }
		}
	}

	test("over HTTP/2 an answer that nobody takes is given up, and the connection goes on") {
		withTlsTestServer({ answersApp() }) { port ->
			Http2TestClient(port).use { client ->
				val started = TimeSource.Monotonic.markNow()
				val stream = client.post("/large/$UNREAD_BYTES", takesAnswer = false)
				stream.send(UNREAD_BODY, last = true)
				eventually(timeout) { answers shouldHaveSize 1 }
				answers.single().isCompleted shouldBe false

				withTimeout(timeout) { answers.single().join() }

				stream.reset.await() shouldBe Http2Error.CANCEL.code()
				started.elapsedNow() shouldBeGreaterThan patience
				val next = client.post("/small")
				next.end()
				next.body.await().decodeToString() shouldBe "small"
			}
		}
	}

	test("over HTTP/1.1 an answer that nobody takes is given up with its connection, before the engine would do it") {
		withTlsTestServer({ answersApp(1.seconds) }) { port ->
			tlsSocket(port).use { socket ->
				val started = TimeSource.Monotonic.markNow()
				socket.request("/large/$UNREAD_BYTES")
				eventually(timeout) { answers shouldHaveSize 1 }
				answers.single().isCompleted shouldBe false

				withTimeout(timeout) { answers.single().join() }

				started.elapsedNow() shouldBeGreaterThan 1.seconds
				started.elapsedNow() shouldBeLessThan ENGINE_PATIENCE
				val received = runCatching { socket.getInputStream().readAllBytes().size }.getOrDefault(0)
				received shouldBeLessThan UNREAD_BYTES
			}
		}
	}

	test("over HTTP/2 a slow client gets all of its answer") {
		withTlsTestServer({ answersApp() }) { port ->
			Http2TestClient(port).use { client ->
				val started = TimeSource.Monotonic.markNow()
				val stream = client.post("/large/$SLOW_HTTP2_BYTES", takesAnswer = false)
				stream.send(UNREAD_BODY, last = true)

				while (!stream.body.isCompleted) {
					stream.takeSome()
					delay(100.milliseconds)
				}

				stream.body.await() shouldBe ByteArray(SLOW_HTTP2_BYTES) { it.toByte() }
				started.elapsedNow() shouldBeGreaterThan patience * 1.5
				withTimeout(timeout) { answers.single().join() }
			}
		}
	}

	test("over HTTP/1.1 a slow client gets all of its answer, and then those to the requests it sent meanwhile") {
		withTlsTestServer({ answersApp() }) { port ->
			tlsSocket(port).use { socket ->
				val started = TimeSource.Monotonic.markNow()
				socket.request("/large/$UNREAD_BYTES")
				socket.request("/small")
				val input = socket.getInputStream()

				val head = input.readHead()
				head shouldStartWith "HTTP/1.1 200 "
				head.lowercase() shouldContain "\r\ncontent-length: $UNREAD_BYTES\r\n"
				var position = 0
				while (position < UNREAD_BYTES) {
					val piece = input.readNBytes(minOf(SLOW_READ_BYTES, UNREAD_BYTES - position))
					piece.indices.all { piece[it] == (position + it).toByte() }.shouldBeTrue()
					piece.size shouldBeGreaterThan 0
					position += piece.size
					delay(200.milliseconds)
				}

				started.elapsedNow() shouldBeGreaterThan patience * 1.5
				input.readHead() shouldStartWith "HTTP/1.1 200 "
				input.readNBytes("small".length).decodeToString() shouldBe "small"
				withTimeout(timeout) { answers.single().join() }
			}
		}
	}

	test("over HTTP/1.1 an answer is over with its last piece, while its connection stays open") {
		withTlsTestServer({ answersApp() }) { port ->
			tlsSocket(port).use { socket ->
				val input = socket.getInputStream()
				socket.request("/streamed")
				input.readHead() shouldStartWith "HTTP/1.1 200 "
				input.readNBytes("5\r\nbegin".length).decodeToString() shouldBe "5\r\nbegin"
				delay(200.milliseconds)
				answers.single().isCompleted shouldBe false

				mayEnd.complete(Unit)

				withTimeout(timeout) { answers.single().join() }
				input.readNBytes("\r\n0\r\n\r\n".length).decodeToString() shouldBe "\r\n0\r\n\r\n"

				socket.request("/large/100")
				withTimeout(timeout) {
					while (answers.size < 2) delay(10.milliseconds)
					answers.last().join()
				}
				input.readHead() shouldContain "100"
			}
		}
	}
}) {
	companion object {

		/** How long Ktor's engine lets an HTTP/1.1 write take where [configureUnreadAnswers] does not see to it. */
		private val ENGINE_PATIENCE = 10.seconds

		/** Size of an answer that no connection takes in before somebody reads it. */
		private const val UNREAD_BYTES = 16 * 1024 * 1024

		/** Size of an answer that the slow HTTP/2 client takes several seconds for. */
		private const val SLOW_HTTP2_BYTES = 768 * 1024

		/** A body that the server does not read before it answers. */
		private val UNREAD_BODY = "hello".encodeToByteArray()

		/** How much of its answer the slow HTTP/1.1 client reads at a time. */
		private const val SLOW_READ_BYTES = 512 * 1024

		/** Send a request for [path] with [UNREAD_BODY]. */
		private fun Socket.request(path: String) = getOutputStream().run {
			val head = "POST $path HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: ${UNREAD_BODY.size}\r\n\r\n"
			write(head.encodeToByteArray() + UNREAD_BODY)
			flush()
		}

		/** Read the head of an answer. */
		private fun InputStream.readHead(): String = buildString {
			while (!endsWith("\r\n\r\n")) {
				val byte = read()
				check(byte >= 0) { "The server closed the connection after: $this" }
				append(byte.toChar())
			}
		}
	}
}
