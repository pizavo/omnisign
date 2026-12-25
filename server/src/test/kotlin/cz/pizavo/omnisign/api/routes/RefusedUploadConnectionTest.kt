package cz.pizavo.omnisign.api.routes

import arrow.core.right
import cz.pizavo.omnisign.api.DocumentRequestPlaces
import cz.pizavo.omnisign.api.Http2TestClient
import cz.pizavo.omnisign.api.addressKeyOf
import cz.pizavo.omnisign.api.exception.UploadTooSlowException
import cz.pizavo.omnisign.api.storedUploads
import cz.pizavo.omnisign.api.withTlsTestServer
import cz.pizavo.omnisign.auth.SESSIONS_DB_FILE_PROPERTY
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.DocumentRequestsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.RateLimitConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.SsoProviderPreset
import cz.pizavo.omnisign.config.TlsConfig
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.repository.ValidationRepository
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.module
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.maps.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.*
import io.mockk.mockk
import io.netty.buffer.UnpooledByteBufAllocator
import io.netty.channel.ChannelOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import java.io.InputStream
import java.net.Socket
import java.net.URI
import java.util.concurrent.LinkedBlockingDeque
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
 * place of a client that hangs up in the middle of its upload comes back, and that of an answer nobody reads yet stays
 * taken.
 *
 * The same holds for every other answer that leaves some of the body unread: behind the server's own TLS connector, a
 * client may send the whole body before it looks at the answer, and the server keeps none of it. Nor does the server
 * take in more than it reads while it works on a document.
 *
 * The validation runs over a repository of the test's. Those of the signatures and the timestamps are mocks without an
 * answer, so that no request reaches the machine's own keys.
 */
class RefusedUploadConnectionTest : FunSpec({

	val timeout = 30.seconds

	val sessionsDb = tempdir().resolve("sessions.db")

	val secrets = ServerSecrets(
		jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive(),
		tlsKeystorePassword = "test1234".sensitive(),
		tlsPrivateKeyPassword = null,
		signingKeystorePassword = null,
		oidcClientSecrets = mapOf("apple" to "client-secret".sensitive()),
	)

	/** What the server was sent as the bodies of its `POST` requests, in the order they came. */
	val bodies = LinkedBlockingDeque<ByteReadChannel>()

	beforeSpec { System.setProperty(SESSIONS_DB_FILE_PROPERTY, sessionsDb.absolutePath) }

	afterSpec { System.clearProperty(SESSIONS_DB_FILE_PROPERTY) }

	beforeTest { bodies.clear() }

	/**
	 * Install the server with [config], the [places] and nothing that works on documents but [validate], which gets the
	 * name of a document and returns the one to report, and beside it a route `/too-slow` that gives its upload up.
	 */
	fun Application.documentServer(
		config: ServerConfig,
		places: DocumentRequestPlaces,
		httpClientEngine: HttpClientEngine? = null,
		validate: suspend (documentName: String) -> String = { it },
	) {
		intercept(ApplicationCallPipeline.Setup) {
			if (call.request.local.method == HttpMethod.Post) bodies += call.request.receiveChannel()
		}
		module(config, secrets, httpClientEngine)
		val validation = object : ValidationRepository {
			override suspend fun validateDocument(parameters: ValidationParameters): OperationResult<ValidationReport> {
				return ValidationReport(
					documentName = validate(parameters.inputName),
					validationTime = Instant.parse("2026-01-01T00:00:00Z"),
					overallResult = ValidationResult.NO_SIGNATURES,
					signatures = emptyList(),
				).right()
			}
		}
		getKoin().loadModules(
			listOf(
				module {
					single { places }
					single<SigningRepository> { mockk() }
					single<ArchivingRepository> { mockk() }
					single { ValidateDocumentUseCase(validation) }
				},
			),
		)
		routing { post("/too-slow") { throw UploadTooSlowException() } }
	}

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
			documentServer(
				ServerConfig(
					listen = ListenConfig(host = "127.0.0.1"),
					operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
					cors = CorsConfig(allowedOrigins = listOf("*")),
				),
				places,
			)
		}.start(wait = false)
		try {
			withTimeout(timeout) { block(server.engine.resolvedConnectors().first().port, places) }
		} finally {
			server.stop(gracePeriodMillis = 100, timeoutMillis = 1000)
		}
	}

	/** Run [block] while [holder], somebody else unless it says otherwise, holds the one place of [places]. */
	suspend fun whileFull(
		places: DocumentRequestPlaces,
		holder: String = "192.0.2.1",
		block: suspend () -> Unit,
	) = coroutineScope {
		val held = launch { places.hold(addressKeyOf(holder)) { awaitCancellation() } }
		eventually(timeout) { places.placesByClient() shouldHaveSize 1 }
		block()
		held.cancel()
	}

	/** The configuration of the server behind TLS, which some tests change further. */
	val tlsConfig = ServerConfig(
		listen = ListenConfig(host = "127.0.0.1"),
		tls = TlsConfig(keystorePath = "signer.test.p12"),
		operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
		cors = CorsConfig(allowedOrigins = listOf("https://app.example")),
		documentRequests = DocumentRequestsConfig(total = 1),
		maxFileSize = MAX_FILE_BYTES,
	)

	/**
	 * Post [REST_BYTES] that begin with [start] to [path] over an HTTP/2 connection to [port], without ending the
	 * body, and look at the answer only once the server has taken all of them. Check that the server then keeps next to
	 * nothing of them in [memory], and that the answer has [status] and names [code].
	 */
	suspend fun postAndLeaveUnread(
		port: Int,
		memory: UnpooledByteBufAllocator,
		path: String,
		status: HttpStatusCode,
		code: String = "",
		headers: Map<String, String> = MULTIPART,
		start: ByteArray = ByteArray(0),
	) = withClue("$path: $status $code") {
		Http2TestClient(port).use { client ->
			val stream = client.post(path, headers, takesAnswer = false)
			stream.send(start.copyOf(REST_BYTES))

			eventually(timeout) {
				stream.sent shouldBe REST_BYTES
				memory.usedBytes() shouldBeLessThan KEPT_BYTES
			}
			stream.takeAnswer()
			stream.status.await() shouldBe status
			stream.body.await().decodeToString() shouldContain code

			val body = bodies.last()
			stream.end()
			eventually(timeout) { body.isClosedForRead shouldBe true }
		}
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

	test("behind TLS and over HTTP/2 the server keeps nothing of a body that is left once it has answered") {
		val places = DocumentRequestPlaces(tlsConfig.documentRequests)
		val memory = UnpooledByteBufAllocator(true)
		withTlsTestServer(
			application = { documentServer(tlsConfig, places) },
			configure = { configureBootstrap = { childOption(ChannelOption.ALLOCATOR, memory) } },
		) { port ->
			val validate = "/api/v1/validate"
			val upload = document(DOCUMENT_BYTES).copyOf(1_000)
			postAndLeaveUnread(port, memory, "/api/v1/sign", HttpStatusCode.Forbidden, "OPERATION_DISABLED")
			postAndLeaveUnread(port, memory, "$validate?profile=seal", HttpStatusCode.BadRequest, "PROFILE_IN_QUERY")
			postAndLeaveUnread(
				port, memory, validate, HttpStatusCode.UnsupportedMediaType, "UNSUPPORTED_MEDIA_TYPE",
				headers = mapOf("content-type" to "application/pdf"),
			)
			postAndLeaveUnread(port, memory, "/api/v1/no-such-route", HttpStatusCode.NotFound)
			postAndLeaveUnread(
				port, memory, validate, HttpStatusCode.PayloadTooLarge, "FILE_TOO_LARGE", start = upload,
			)
			postAndLeaveUnread(
				port, memory, validate, HttpStatusCode.PayloadTooLarge, "PAYLOAD_TOO_LARGE",
				headers = MULTIPART + ("content-length" to REST_BYTES.toString()),
			)
			postAndLeaveUnread(
				port, memory, validate, HttpStatusCode.Forbidden,
				headers = MULTIPART + ("origin" to "https://elsewhere.example"),
			)
			postAndLeaveUnread(port, memory, "/too-slow", HttpStatusCode.RequestTimeout, "UPLOAD_TOO_SLOW")
			whileFull(places) {
				postAndLeaveUnread(port, memory, validate, HttpStatusCode.ServiceUnavailable, "SERVER_BUSY")
			}
			whileFull(places, holder = "127.0.0.1") {
				postAndLeaveUnread(
					port, memory, validate, HttpStatusCode.TooManyRequests, "TOO_MANY_DOCUMENT_REQUESTS",
				)
			}
			postAndLeaveUnread(port, memory, validate, HttpStatusCode.OK, "NO_SIGNATURES", start = document(1_000))
			places.placesByClient() shouldBe emptyMap()
			storedUploads(DOCUMENT_START) shouldHaveSize 0
		}
	}

	test("nor of one that a missing sign-in, the rate limit or the callback of a provider refuses") {
		val memory = UnpooledByteBufAllocator(true)
		val apple = OidcProviderConfig(
			name = "apple",
			preset = SsoProviderPreset.APPLE,
			clientId = "com.example.omnisign",
			allowedEmailDomains = listOf("contoso.com"),
			scopes = listOf("openid", "email"),
		)
		val discovery = MockEngine {
			respond(
				"""{"issuer":"https://appleid.apple.com","authorization_endpoint":"https://idp.example/authorize",""" +
					""""token_endpoint":"https://idp.example/token","jwks_uri":"https://idp.example/keys"}""",
				headers = headersOf(HttpHeaders.ContentType, "application/json"),
			)
		}
		val config = tlsConfig.copy(
			auth = AuthConfig(
				enabled = true,
				providers = listOf(apple),
				oauthStateSecret = "oauth-state-secret-padded-to-at-least-64-bytes-for-hmac-nonce-key!".sensitive(),
			),
			rateLimiting = RateLimitConfig(api = RateLimitConfig.Zone(limit = 1, refillPeriodSeconds = 3_600)),
		)
		withTlsTestServer(
			application = { documentServer(config, DocumentRequestPlaces(config.documentRequests), discovery) },
			configure = { configureBootstrap = { childOption(ChannelOption.ALLOCATOR, memory) } },
		) { port ->
			postAndLeaveUnread(port, memory, "/api/v1/validate", HttpStatusCode.Unauthorized)
			postAndLeaveUnread(
				port, memory, "/api/v1/validate", HttpStatusCode.TooManyRequests, "RATE_LIMIT_EXCEEDED",
			)
			postAndLeaveUnread(
				port, memory, "/auth/callback/apple", HttpStatusCode.PayloadTooLarge, "PAYLOAD_TOO_LARGE",
				headers = mapOf("content-type" to "application/x-www-form-urlencoded"),
			)
		}
	}

	test("behind TLS and over HTTP/2 the server takes in no more than it reads while it works on a document") {
		val memory = UnpooledByteBufAllocator(true)
		val validating = CompletableDeferred<Unit>()
		val mayAnswer = CompletableDeferred<Unit>()
		withTlsTestServer(
			application = {
				documentServer(tlsConfig, DocumentRequestPlaces(tlsConfig.documentRequests)) { name ->
					validating.complete(Unit)
					mayAnswer.await()
					name
				}
			},
			configure = { configureBootstrap = { childOption(ChannelOption.ALLOCATOR, memory) } },
		) { port ->
			Http2TestClient(port).use { client ->
				val document = document(1_000)
				val stream = client.post("/api/v1/validate", MULTIPART)
				stream.send(document)
				validating.await()
				stream.send(ByteArray(REST_BYTES))

				delay(1.seconds)
				stream.sent shouldBeLessThan READ_AHEAD_BYTES
				memory.usedBytes() shouldBeLessThan KEPT_BYTES
				mayAnswer.complete(Unit)

				stream.body.await().decodeToString() shouldContain "NO_SIGNATURES"
				eventually(timeout) {
					stream.sent shouldBe document.size + REST_BYTES
					memory.usedBytes() shouldBeLessThan KEPT_BYTES
				}
			}
		}
	}

	test("a document keeps its place until its client has taken the answer or is gone, but its file goes at once") {
		val places = DocumentRequestPlaces(tlsConfig.documentRequests)
		withTlsTestServer(
			application = { documentServer(tlsConfig, places) { "x".repeat(LARGE_ANSWER_BYTES) } },
		) { port ->
			for (takesAnswer in listOf(true, false)) {
				Http2TestClient(port).use { client ->
					val unread = client.post("/api/v1/validate", MULTIPART, takesAnswer = false)
					unread.send(document(1_000), last = true)
					eventually(timeout) { places.placesByClient() shouldHaveSize 1 }
					delay(1.seconds)
					places.placesByClient() shouldBe mapOf(addressKeyOf("127.0.0.1") to 1)
					storedUploads(DOCUMENT_START) shouldHaveSize 0

					val next = client.post("/api/v1/validate", MULTIPART)
					next.send(document(1_000), last = true)
					next.status.await() shouldBe HttpStatusCode.TooManyRequests

					if (takesAnswer) {
						unread.takeAnswer()
						unread.status.await() shouldBe HttpStatusCode.OK
						unread.body.await().decodeToString() shouldContain "x".repeat(LARGE_ANSWER_BYTES)
					} else {
						client.close()
					}
					eventually(timeout) { places.placesByClient() shouldBe emptyMap() }
				}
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

		/** The header of a multipart request over HTTP/2. */
		private val MULTIPART = mapOf("content-type" to "multipart/form-data; boundary=$BOUNDARY")

		/** Size of the document the tests send: more than the mebibyte a ktor-io channel buffers for its reader. */
		private const val DOCUMENT_BYTES = 3 * 1024 * 1024

		/** How large a file the server behind TLS takes. */
		private const val MAX_FILE_BYTES = 1024L * 1024

		/** Size of the bodies of which the server behind TLS reads the start at most. */
		private const val REST_BYTES = 16 * 1024 * 1024

		/** What the server may keep of such a body in Netty's buffers: a few windows of 64 KiB. */
		private const val KEPT_BYTES = 512L * 1024

		/** More than the mebibyte that a ktor-io channel buffers and the windows of 64 KiB beside it. */
		private const val READ_AHEAD_BYTES = 3 * 1024 * 1024 / 2

		/** Size of an answer that no HTTP/2 client's window lets through before the client reads some of it. */
		private const val LARGE_ANSWER_BYTES = 1024 * 1024

		/** How the documents of this spec begin, by which it tells its own uploads from others. */
		private val DOCUMENT_START = "%PDF-${Uuid.random()}"

		/** How many bytes of buffers this allocator has handed out and not got back. */
		fun UnpooledByteBufAllocator.usedBytes(): Long = metric().run { usedDirectMemory() + usedHeapMemory() }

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
