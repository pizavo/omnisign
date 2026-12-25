package cz.pizavo.omnisign.api.routes

import arrow.core.right
import cz.pizavo.omnisign.api.DocumentRequestPlaces
import cz.pizavo.omnisign.api.addressKeyOf
import cz.pizavo.omnisign.api.storedUploads
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.DocumentRequestsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.repository.ValidationRepository
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.module
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.utils.io.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import java.io.InputStream
import java.net.Socket
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toJavaDuration
import kotlin.uuid.Uuid
import java.net.http.HttpClient as JdkHttpClient
import java.net.http.HttpRequest as JdkHttpRequest
import java.net.http.HttpResponse as JdkHttpResponse

/**
 * Verifies on Netty what a document the server has no place for does to its connection: over HTTP/1.1 the refusal comes
 * while the document is still being sent, nothing of it is stored, and the connection serves the next request once the
 * rest has arrived; over HTTP/2 the rest of the document is not kept either, and the connection goes on serving. The
 * place of a client that hangs up in the middle of its upload comes back.
 */
class RefusedUploadConnectionTest : FunSpec({

	val timeout = 30.seconds

	/** What the server was sent as the bodies of its `POST` requests, in the order they came. */
	val bodies = LinkedBlockingQueue<ByteReadChannel>()

	beforeTest { bodies.clear() }

	/** Run the server on Netty, with one place for documents and HTTP/2 without TLS, and run [block] with its port. */
	suspend fun withServer(block: suspend (port: Int, places: DocumentRequestPlaces) -> Unit) {
		val places = DocumentRequestPlaces(DocumentRequestsConfig(total = 1))
		val server = embeddedServer(Netty, configure = {
			connector {
				host = "127.0.0.1"
				port = 0
			}
			enableH2c = true
		}) {
			intercept(ApplicationCallPipeline.Setup) {
				if (call.request.local.method == HttpMethod.Post) bodies += call.request.receiveChannel()
			}
			module(
				ServerConfig(
					listen = ListenConfig(host = "127.0.0.1"),
					operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
					cors = CorsConfig(allowedOrigins = listOf("*")),
				),
			)
			getKoin().loadModules(
				listOf(
					module {
						single { places }
						single {
							ValidateDocumentUseCase(
								object : ValidationRepository {
									override suspend fun validateDocument(parameters: ValidationParameters) =
										ValidationReport(
											documentName = parameters.inputName,
											validationTime = Instant.parse("2026-01-01T00:00:00Z"),
											overallResult = ValidationResult.NO_SIGNATURES,
											signatures = emptyList(),
										).right()
								},
							)
						}
					},
				),
			)
		}.start(wait = false)
		try {
			withTimeout(timeout) { block(server.engine.resolvedConnectors().first().port, places) }
		} finally {
			server.stop(gracePeriodMillis = 100, timeoutMillis = 1000)
		}
	}

	/** Run [block] while somebody else holds the one place of [places]. */
	suspend fun whileFull(places: DocumentRequestPlaces, block: suspend () -> Unit) = coroutineScope {
		val held = launch { places.hold(addressKeyOf("192.0.2.1")) { awaitCancellation() } }
		eventually(timeout) { places.placesByClient() shouldHaveSize 1 }
		block()
		held.cancel()
	}

	test("over HTTP/1.1 a refusal comes before the document, stores nothing and leaves the connection usable") {
		withServer { port, places ->
			whileFull(places) {
				Socket("127.0.0.1", port).use { socket ->
					socket.soTimeout = timeout.inWholeMilliseconds.toInt()
					val document = document(DOCUMENT_BYTES)
					socket.send(validationHead(document.size))
					socket.send(document.copyOf(DOCUMENT_BYTES / 2))

					val refusal = socket.getInputStream().readAnswer()

					refusal shouldStartWith "HTTP/1.1 503 "
					refusal shouldContain "SERVER_BUSY"
					storedUploads(DOCUMENT_START) shouldHaveSize 0

					socket.send(document.copyOfRange(DOCUMENT_BYTES / 2, document.size))
					socket.send("GET /api/v1/health HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".encodeToByteArray())
					socket.getInputStream().readAnswer() shouldStartWith "HTTP/1.1 200 "
				}
			}
		}
	}

	test("over HTTP/2 the rest of a refused document is discarded and the connection stays usable") {
		withServer { port, places ->
			val base = URI("http://127.0.0.1:$port/")
			JdkHttpClient.newBuilder().version(JdkHttpClient.Version.HTTP_2).build().use { client ->
				val text = JdkHttpResponse.BodyHandlers.ofString()
				val health = JdkHttpRequest.newBuilder(base.resolve("/api/v1/health"))
					.timeout(timeout.toJavaDuration())
					.build()
				client.sendAsync(health, text).await().version() shouldBe JdkHttpClient.Version.HTTP_2

				val validation = JdkHttpRequest.newBuilder(base.resolve("/api/v1/validate"))
					.timeout(timeout.toJavaDuration())
					.header(HttpHeaders.ContentType, "multipart/form-data; boundary=$BOUNDARY")
					.POST(JdkHttpRequest.BodyPublishers.ofByteArray(document(DOCUMENT_BYTES)))
					.build()
				whileFull(places) {
					val refusal = client.sendAsync(validation, text).await()
					refusal.version() shouldBe JdkHttpClient.Version.HTTP_2
					refusal.statusCode() shouldBe HttpStatusCode.ServiceUnavailable.value
					refusal.headers().firstValue(HttpHeaders.RetryAfter).get() shouldBe "10"

					val body = bodies.single()
					eventually(timeout) { body.isClosedForRead shouldBe true }
					client.sendAsync(health, text).await().statusCode() shouldBe HttpStatusCode.OK.value
				}

				client.sendAsync(validation, text).await().statusCode() shouldBe HttpStatusCode.OK.value
			}
		}
	}

	test("a client that hangs up in the middle of its upload gives its place back, and its file is deleted") {
		withServer { port, places ->
			Socket("127.0.0.1", port).use { socket ->
				val document = document(DOCUMENT_BYTES)
				socket.send(validationHead(document.size))
				socket.send(document.copyOf(DOCUMENT_BYTES / 2))
				eventually(timeout) {
					places.placesByClient() shouldBe mapOf(addressKeyOf("127.0.0.1") to 1)
					storedUploads(DOCUMENT_START) shouldHaveSize 1
				}
			}

			eventually(timeout) {
				places.placesByClient() shouldBe emptyMap()
				storedUploads(DOCUMENT_START) shouldHaveSize 0
			}
		}
	}
}) {
	companion object {

		/** Boundary of the multipart validation requests. */
		private const val BOUNDARY = "omnisign-refusal-test"

		/** Size of the document the tests send: more than the mebibyte a ktor-io channel buffers for its reader. */
		private const val DOCUMENT_BYTES = 3 * 1024 * 1024

		/** How the documents of this spec begin, by which it tells its own uploads from others. */
		private val DOCUMENT_START = "%PDF-${Uuid.random()}"

		/** A multipart body whose file part has [size] bytes. */
		fun document(size: Int): ByteArray =
			("--$BOUNDARY\r\nContent-Disposition: form-data; name=\"file\"; filename=\"document.pdf\"\r\n" +
				"Content-Type: application/pdf\r\n\r\n").encodeToByteArray() +
				DOCUMENT_START.encodeToByteArray().copyOf(size) + "\r\n--$BOUNDARY--\r\n".encodeToByteArray()

		/** The head of a `POST /api/v1/validate` request over HTTP/1.1 whose body has [length] bytes. */
		fun validationHead(length: Int): ByteArray =
			("POST /api/v1/validate HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: $length\r\n" +
				"Content-Type: multipart/form-data; boundary=$BOUNDARY\r\n\r\n").encodeToByteArray()

		/** Send [bytes] to the server. */
		fun Socket.send(bytes: ByteArray) = getOutputStream().run {
			write(bytes)
			flush()
		}

		/** Read one answer whose head gives its `Content-Length`: the head and the body as one text. */
		fun InputStream.readAnswer(): String {
			val head = StringBuilder()
			while (!head.endsWith("\r\n\r\n")) {
				val byte = read()
				check(byte >= 0) { "The server closed the connection after: $head" }
				head.append(byte.toChar())
			}
			val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
			return head.toString() + readNBytes(length).decodeToString()
		}
	}
}
