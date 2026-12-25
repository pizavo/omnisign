package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.model.responses.ApiError
import io.kotest.core.spec.style.FunSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.future.await
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.net.URI
import kotlin.time.Duration.Companion.seconds
import java.net.http.HttpClient as JdkHttpClient
import java.net.http.HttpRequest as JdkHttpRequest
import java.net.http.HttpResponse as JdkHttpResponse
import kotlin.time.toJavaDuration

/**
 * Verifies that [configureRequestBodyLimit] holds request bodies to its limit whether or not they
 * declare a length: a body that declares more is refused before the route reads any of it, a chunked
 * one fails once it passes the limit, and both are answered with `413 PAYLOAD_TOO_LARGE`. A body that
 * is no multipart one may be much smaller only. A call whose route reads only part of its body still
 * completes, with nothing left reading the body.
 */
class RequestBodyLimitTest : FunSpec({

	/**
	 * Install a limit of [uploads] bytes for multipart bodies, and the limit there is for others, in front of a
	 * route `/length`, which answers with the length of the body, and a route `/unread`, which answers without
	 * reading the body.
	 */
	fun ApplicationTestBuilder.limitedApp(uploads: Long = LIMIT) {
		application {
			configureSerialization()
			configureRequestBodyLimit(uploads)
			configureStatusPages()
			routing {
				post("/length") { call.respondText(call.receiveText().length.toString()) }
				post("/unread") {
					call.receiveChannel()
					call.respondText("received")
				}
			}
		}
	}

	/** Check that the response is `413` and carries the code `PAYLOAD_TOO_LARGE`. */
	suspend fun HttpResponse.shouldBePayloadTooLarge() {
		status shouldBe HttpStatusCode.PayloadTooLarge
		Json.decodeFromString<ApiError>(bodyAsText()).error shouldBe "PAYLOAD_TOO_LARGE"
	}

	test("a body as large as the limit is received whole") {
		testApplication {
			limitedApp()
			val response = client.post("/length") { setBody(upload(LIMIT.toInt())) }
			response.status shouldBe HttpStatusCode.OK
			response.bodyAsText() shouldBe LIMIT.toString()
		}
	}

	test("a body that declares more than the limit is refused before the route reads any of it") {
		testApplication {
			limitedApp()
			client.post("/unread") { setBody(upload(LIMIT.toInt() + 1)) }.shouldBePayloadTooLarge()
		}
	}

	test("a chunked body as large as the limit is received whole") {
		testApplication {
			limitedApp()
			val response = client.post("/length") { setBody(chunked(LIMIT.toInt())) }
			response.status shouldBe HttpStatusCode.OK
			response.bodyAsText() shouldBe LIMIT.toString()
		}
	}

	test("a chunked body larger than the limit fails once the route reads past the limit") {
		testApplication {
			limitedApp()
			client.post("/length") { setBody(chunked(LIMIT.toInt() + 1)) }.shouldBePayloadTooLarge()
		}
	}

	test("a body that is no multipart one is held to 64 KiB, however large an upload may be") {
		testApplication {
			limitedApp(uploads = 4L * SMALL_BODY_BYTES)
			val types = listOf(ContentType.Application.Json, ContentType.Text.Plain, ContentType.Application.FormUrlEncoded)

			types.forEach { type ->
				client.post("/length") { setBody(chunked(SMALL_BODY_BYTES, type)) }
					.bodyAsText() shouldBe SMALL_BODY_BYTES.toString()
				client.post("/length") { setBody(chunked(SMALL_BODY_BYTES + 1, type)) }.shouldBePayloadTooLarge()
				client.post("/unread") {
					setBody(ByteArrayContent(ByteArray(SMALL_BODY_BYTES + 1), type))
				}.shouldBePayloadTooLarge()
			}
			client.post("/unread") { setBody(ByteArrayContent(ByteArray(SMALL_BODY_BYTES + 1))) }.shouldBePayloadTooLarge()
			client.post("/length") { setBody(chunked(4 * SMALL_BODY_BYTES)) }
				.bodyAsText() shouldBe (4 * SMALL_BODY_BYTES).toString()
		}
	}

	test("of several content types in one header the last one says whether a body is an upload, as for Ktor") {
		testApplication {
			limitedApp(uploads = 4L * SMALL_BODY_BYTES)

			/** The status of the answer to a body of more than 64 KiB whose `Content-Type` header is [type] as it stands. */
			suspend fun answerTo(type: String): HttpStatusCode = client.post("/length") {
				setBody(
					object : OutgoingContent.ByteArrayContent() {
						override val headers = headersOf(HttpHeaders.ContentType, type)

						override fun bytes(): ByteArray = ByteArray(SMALL_BODY_BYTES + 1)
					}
				)
			}.status

			listOf(
				"multipart/form-data" to HttpStatusCode.OK,
				" Multipart/Mixed; boundary=a" to HttpStatusCode.OK,
				"application/json, multipart/form-data" to HttpStatusCode.OK,
				"multipart/form-data, application/json" to HttpStatusCode.PayloadTooLarge,
				"multipart/x;q=1, text/plain" to HttpStatusCode.PayloadTooLarge,
				"multipart" to HttpStatusCode.BadRequest,
				"multipart/" to HttpStatusCode.BadRequest,
			).forAll { (type, answer) -> answerTo(type) shouldBe answer }
		}
	}

	test("on Netty, a call whose route reads only the start of its body completes") {
		val callJob = CompletableDeferred<Job>()
		val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
			configureRequestBodyLimit(PARTLY_READ_LIMIT, maxSmallBytes = PARTLY_READ_LIMIT)
			routing {
				post("/first-byte") {
					callJob.complete(call.coroutineContext.job)
					call.receiveChannel().readByte()
					call.respondText("read one byte")
				}
			}
		}.start(wait = false)
		try {
			val port = server.engine.resolvedConnectors().first().port
			val request = JdkHttpRequest.newBuilder(URI("http://127.0.0.1:$port/first-byte"))
				.version(JdkHttpClient.Version.HTTP_1_1)
				.timeout(REQUEST_TIMEOUT_SECONDS.seconds.toJavaDuration())
				.POST(JdkHttpRequest.BodyPublishers.ofByteArray(ByteArray(PARTLY_READ_BODY_BYTES)))
				.build()
			val response = JdkHttpClient.newHttpClient().use { client ->
				client.sendAsync(request, JdkHttpResponse.BodyHandlers.ofString()).await()
			}
			response.statusCode() shouldBe HttpStatusCode.OK.value
			withTimeout(CALL_COMPLETION_TIMEOUT) { callJob.await().join() }
		} finally {
			server.stop(gracePeriodMillis = 100, timeoutMillis = 1000)
		}
	}
}) {
	companion object {

		/** The limit for multipart bodies the test application installs unless a test sets another, in bytes. */
		private const val LIMIT = 4096L

		/** The most a body of any other kind may have, in bytes. */
		private const val SMALL_BODY_BYTES = 64 * 1024

		/**
		 * A body of [size] bytes of the given [type] that declares no length, so the client sends it
		 * chunked, written in small pieces the way a streaming upload arrives.
		 */
		fun chunked(
			size: Int,
			type: ContentType = ContentType.MultiPart.FormData,
		): OutgoingContent = object : OutgoingContent.WriteChannelContent() {
			override val contentType = type

			override suspend fun writeTo(channel: ByteWriteChannel) {
				val piece = ByteArray(PIECE_BYTES) { 'a'.code.toByte() }
				var written = 0
				while (written < size) {
					val length = minOf(PIECE_BYTES, size - written)
					channel.writeFully(piece, 0, length)
					written += length
				}
			}
		}

		/** A multipart body of [size] bytes that declares its length. */
		fun upload(size: Int): OutgoingContent =
			TextContent("a".repeat(size), ContentType.MultiPart.FormData)

		/** Size in bytes of each piece [chunked] writes. */
		private const val PIECE_BYTES = 512

		/** The body limit of the server whose route reads only the first byte of its body. */
		private const val PARTLY_READ_LIMIT = 8L * 1024 * 1024

		/**
		 * Size of the body that route receives: within [PARTLY_READ_LIMIT], and larger than the
		 * mebibyte a ktor-io channel buffers before its writer has to wait for a reader.
		 */
		private const val PARTLY_READ_BODY_BYTES = 3 * 1024 * 1024

		/** How long the client waits for the partly read call's response. */
		private const val REQUEST_TIMEOUT_SECONDS = 30L

		/** How long the partly read call may take to complete after its response arrives. */
		private val CALL_COMPLETION_TIMEOUT = 5.seconds
	}
}
