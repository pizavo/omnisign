package cz.pizavo.omnisign.plugins

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.api.Http2TestClient
import cz.pizavo.omnisign.api.tlsSocket
import cz.pizavo.omnisign.api.withTlsTestServer
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.netty.buffer.UnpooledByteBufAllocator
import io.netty.channel.ChannelOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Verifies on Netty, over HTTP/2 with TLS and over HTTP/1.1, that [configureUnreadBodies] lets a body in only as fast
 * as it is read, and that once a request has been answered the rest of its body is discarded, for a limited time and
 * without a trace in the log, whether its reader has stopped, failed or cancelled it, or never begun.
 */
class UnreadBodiesTest : FunSpec({

	val timeout = 30.seconds
	val limit = 1.seconds

	/** The jobs of the calls of the routes, in the order they came. */
	val calls = mutableListOf<Job>()

	/** Opened by the test to let the route `/reads` begin to read. */
	var mayRead = CompletableDeferred<Unit>()

	/** How many bytes `/reads` got, once their end or a failure has come. */
	var bytesRead = CompletableDeferred<Int>()

	beforeTest {
		calls.clear()
		mayRead = CompletableDeferred()
		bytesRead = CompletableDeferred()
	}

	/** The plugin beside a limit for bodies, and routes that differ in what they do with theirs. */
	fun Application.unreadBodiesApp(bodyLimit: Duration = limit) {
		configureUnreadBodies(bodyLimit)
		configureRequestBodyLimit(BODY_LIMIT, maxSmallBytes = BODY_LIMIT)
		routing {
			post("/reads") {
				calls += call.coroutineContext.job
				val body = call.receiveChannel()
				mayRead.await()
				val checksum = CRC32()
				val buffer = ByteArray(8 * 1024)
				var size = 0
				while (true) {
					val read = body.readAvailable(buffer)
					if (read < 0) break
					checksum.update(buffer, 0, read)
					size += read
				}
				bytesRead.complete(size)
				call.respondText(checksum.value.toString())
			}
			post("/refuses") {
				calls += call.coroutineContext.job
				call.respondBytes(ByteArray(ANSWER_BYTES) { it.toByte() })
			}
			post("/cancels") {
				call.receiveChannel().cancel()
				call.respondText("cancelled")
			}
			post("/fails") { error("broken") }
		}
	}

	/** Run [block] and return the warnings, errors and stack traces that were logged meanwhile. */
	suspend fun loggedDuring(block: suspend () -> Unit): List<ILoggingEvent> {
		val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		root.addAppender(appender)
		try {
			block()
		} finally {
			root.detachAppender(appender)
		}
		return appender.list.filter { it.throwableProxy != null || it.level.isGreaterOrEqual(Level.WARN) }
	}

	test("over HTTP/2 a body is let in only as fast as it is read, and arrives whole") {
		withTlsTestServer({ unreadBodiesApp() }) { port ->
			Http2TestClient(port).use { client ->
				val body = Random(1).nextBytes(LARGE_BODY_BYTES)
				val stream = client.post("/reads")
				stream.send(body, last = true)
				eventually(timeout) { stream.sent shouldBeGreaterThan READ_AHEAD_BYTES / 2 }
				delay(500.milliseconds)
				stream.sent shouldBeLessThan READ_AHEAD_BYTES

				mayRead.complete(Unit)

				stream.body.await().decodeToString() shouldBe CRC32().apply { update(body) }.value.toString()
			}
		}
	}

	test("over HTTP/2 nothing piles up beside a body that nobody reads, however small its frames or what else comes") {
		val memory = UnpooledByteBufAllocator(true)
		withTlsTestServer(
			application = { unreadBodiesApp() },
			configure = { configureBootstrap = { childOption(ChannelOption.ALLOCATOR, memory) } },
		) { port ->
			Http2TestClient(port).use { client ->
				val first = Random(1).nextBytes(FULL_BUFFER_BYTES)
				val tiny = Random(2).nextBytes(TINY_FRAMES)
				val stream = client.post("/reads")
				stream.send(first)
				eventually(timeout) { stream.sent shouldBe first.size }
				stream.sendOneByOne(tiny)
				stream.sendUncovered(UNCOVERED_FRAMES)
				withTimeout(timeout) { client.ping().await() }

				eventually(timeout) { memory.usedBytes() shouldBeLessThan KEPT_BYTES }
				bytesRead.isCompleted shouldBe false
				mayRead.complete(Unit)
				stream.end()

				val checksum = CRC32().apply { update(first + tiny) }
				stream.body.await().decodeToString() shouldBe checksum.value.toString()
			}
		}
	}

	test("over HTTP/2 a request whose client never stops sending is ended without an error once its answer is out") {
		withTlsTestServer({ unreadBodiesApp() }) { port ->
			Http2TestClient(port).use { client ->
				val stream = client.post("/refuses", takesAnswer = false)
				coroutineScope {
					val sending = sendForEver { stream.send(it) }
					delay(limit * 3)
					val sent = stream.sent
					eventually(timeout) { stream.sent shouldBeGreaterThan sent }

					stream.takeAnswer()

					stream.body.await() shouldBe ByteArray(ANSWER_BYTES) { it.toByte() }
					stream.reset.await() shouldBe 0
					sending.cancel()
				}
				withTimeout(timeout) { calls.single().join() }
			}
		}
	}

	test("over HTTP/1.1 the connection of a client that never stops sending is closed once its answer is out") {
		withTlsTestServer({ unreadBodiesApp() }) { port ->
			tlsSocket(port).use { socket ->
				val started = TimeSource.Monotonic.markNow()
				val request = "POST /refuses HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\n"
				socket.getOutputStream().write(request.encodeToByteArray())
				coroutineScope {
					val sending = sendForEver { bytes ->
						val size = "${bytes.size.toString(16)}\r\n"
						socket.getOutputStream().run {
							write(size.encodeToByteArray() + bytes + "\r\n".encodeToByteArray())
							flush()
						}
					}
					val input = socket.getInputStream()
					input.readHead() shouldStartWith "HTTP/1.1 200 "
					input.readNBytes(ANSWER_BYTES) shouldBe ByteArray(ANSWER_BYTES) { it.toByte() }

					val end = runCatching { input.read() }

					end.fold({ it shouldBe -1 }, { (it is IOException) shouldBe true })
					started.elapsedNow() shouldBeGreaterThan limit
					started.elapsedNow() shouldBeLessThan timeout
					sending.cancel()
				}
				withTimeout(timeout) { calls.single().join() }
			}
		}
	}

	test("an exception that nobody handled is answered while the body is still on its way") {
		withTlsTestServer({ unreadBodiesApp() }) { port ->
			Http2TestClient(port).use { client ->
				val stream = client.post("/fails")
				stream.send(ByteArray(1_000))

				stream.status.await() shouldBe HttpStatusCode.InternalServerError
				stream.body.await().decodeToString() shouldBe "broken"
			}
		}
	}

	test("the rest of a body that its reader cancelled is discarded as any other") {
		withTlsTestServer({ unreadBodiesApp() }) { port ->
			Http2TestClient(port).use { client ->
				val stream = client.post("/cancels")
				stream.send(ByteArray(LARGE_BODY_BYTES), last = true)

				stream.body.await().decodeToString() shouldBe "cancelled"
				eventually(timeout) { stream.sent shouldBe LARGE_BODY_BYTES }
			}
		}
	}

	test("a client that cancels the request or hangs up after its answer ends it, without a trace in the log") {
		withTlsTestServer({ unreadBodiesApp(timeout * 10) }) { port ->
			loggedDuring {
				for (leave in listOf<(Http2TestClient, Http2TestClient.Stream) -> Unit>(
					{ _, stream -> stream.cancel() },
					{ client, _ -> client.close() },
				)) {
					val client = Http2TestClient(port)
					val stream = client.post("/refuses")
					stream.send(ByteArray(1_000))
					stream.body.await().size shouldBe ANSWER_BYTES

					leave(client, stream)

					withTimeout(timeout) { calls.last().join() }
					client.close()
				}
			}.map { it.formattedMessage }.shouldBeEmpty()
			calls.size shouldBe 2
		}
	}

	test("over HTTP/2 the reader of a body hears that its connection is gone") {
		withTlsTestServer({ unreadBodiesApp() }) { port ->
			mayRead.complete(Unit)
			Http2TestClient(port).use { client ->
				client.post("/reads").send(ByteArray(1_000))
				eventually(timeout) { calls.size shouldBe 1 }
			}

			withTimeout(timeout) { bytesRead.await() } shouldBe 1_000
		}
	}
}) {
	companion object {

		/** Size of the bodies that are to be let in piece by piece or thrown away. */
		private const val LARGE_BODY_BYTES = 16 * 1024 * 1024

		/** More than the mebibyte that ktor-io reads ahead of a reader and the two windows of 64 KiB beside it. */
		private const val READ_AHEAD_BYTES = 3 * 1024 * 1024 / 2

		/** The body limit of the test application. */
		private const val BODY_LIMIT = 2L * LARGE_BODY_BYTES

		/** Size of the answer of `/refuses`: more than a stream's flow-control window. */
		private const val ANSWER_BYTES = 200 * 1024

		/**
		 * A little more than the mebibyte that ktor-io reads ahead. Once a client has sent as much, the engine takes no
		 * more until somebody reads.
		 */
		private const val FULL_BUFFER_BYTES = 1024 * 1024 + 4 * 1024

		/** How many frames of one byte follow, of which only as many come at first as the client's window has bytes. */
		private const val TINY_FRAMES = 60_000

		/** How many frames of 16 KiB that no window covers a client sends then. */
		private const val UNCOVERED_FRAMES = 1024

		/** What the server may keep of all these frames in Netty's buffers, beside the bytes of the body. */
		private const val KEPT_BYTES = 128L * 1024

		/** How many bytes of buffers this allocator has handed out and not got back. */
		private fun UnpooledByteBufAllocator.usedBytes(): Long = metric().run { usedDirectMemory() + usedHeapMemory() }

		/** Read the head of an answer. */
		private fun InputStream.readHead(): String = buildString {
			while (!endsWith("\r\n\r\n")) {
				val byte = read()
				check(byte >= 0) { "The server closed the connection after: $this" }
				append(byte.toChar())
			}
		}

		/** Go on calling [send] with bytes until the job is cancelled or a call fails. */
		private fun CoroutineScope.sendForEver(send: (ByteArray) -> Unit): Job = launch(Dispatchers.IO) {
			val bytes = ByteArray(16 * 1024)
			try {
				while (isActive) {
					send(bytes)
					delay(10.milliseconds)
				}
			} catch (_: IOException) {
			}
		}
	}
}
