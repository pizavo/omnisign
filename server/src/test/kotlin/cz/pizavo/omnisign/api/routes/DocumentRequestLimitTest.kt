package cz.pizavo.omnisign.api.routes

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.api.ClientKey
import cz.pizavo.omnisign.api.DocumentOperationLimiter
import cz.pizavo.omnisign.api.DocumentRequestPlaces
import cz.pizavo.omnisign.api.addressKeyOf
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.api.storedUploads
import cz.pizavo.omnisign.auth.AuthenticatedPrincipal
import cz.pizavo.omnisign.auth.JwtSessionService
import cz.pizavo.omnisign.auth.SESSIONS_DB_FILE_PROPERTY
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.DocumentRequestsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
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
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.testing.*
import io.ktor.utils.io.*
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Verifies that the routes which work on a document hold their requests to `documentRequests`: what counts against a
 * client and against everyone, how a request over a limit is refused, that a request refused for another reason never
 * takes a place, and that a place comes back however its request ends.
 *
 * Ktor's test engine reports every peer as `localhost`, so each request names in a header the address the server is to
 * take for its sender's. The validation runs over a repository of the test's. Those of the signatures and the
 * timestamps are mocks without an answer, so that no request reaches the machine's own keys, not even one the server
 * should have refused.
 */
class DocumentRequestLimitTest : FunSpec({

	val timeout = 30.seconds
	val alice = "192.0.2.1"
	val bob = "192.0.2.2"
	val carol = "192.0.2.3"
	val routes = listOf("/api/v1/validate", "/api/v1/sign", "/api/v1/timestamp", "/api/v1/timestamp/inspect")

	val jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive()
	val authConfig = AuthConfig(enabled = true, providers = emptyList())
	val secrets = ServerSecrets(
		jwtSecret = jwtSecret,
		tlsKeystorePassword = null,
		tlsPrivateKeyPassword = null,
		signingKeystorePassword = null,
		oidcClientSecrets = emptyMap(),
	)
	val sessionsDb = tempdir().resolve("sessions.db")

	beforeSpec { System.setProperty(SESSIONS_DB_FILE_PROPERTY, sessionsDb.absolutePath) }

	afterSpec { System.clearProperty(SESSIONS_DB_FILE_PROPERTY) }

	val report = ValidationReport(
		documentName = "document.pdf",
		validationTime = Instant.parse("2026-01-01T00:00:00Z"),
		overallResult = ValidationResult.NO_SIGNATURES,
		signatures = emptyList(),
	)

	/** How the documents of this spec begin, by which it tells its own uploads from others. */
	val documentStart = "%PDF-${Uuid.random()}"

	/** The start of a multipart body whose file part goes on. */
	val bodyStart = "--$BOUNDARY\r\nContent-Disposition: form-data; name=\"file\"; filename=\"document.pdf\"\r\n\r\n" +
		documentStart + " ".repeat(1_000)

	/** The end of the body [bodyStart] begins. */
	val bodyEnd = "\r\n--$BOUNDARY--\r\n"

	/**
	 * Run the server with [limits] and, unless [authenticated], open to everyone, working on one document at a time
	 * with [validate], and run [block] with the places its routes take.
	 */
	fun withLimits(
		limits: DocumentRequestsConfig,
		allowed: Set<AllowedOperation> = AllowedOperation.entries.toSet(),
		authenticated: Boolean = false,
		validate: suspend () -> OperationResult<ValidationReport> = { report.right() },
		block: suspend ApplicationTestBuilder.(DocumentRequestPlaces) -> Unit,
	) = testApplication {
		val places = CompletableDeferred<DocumentRequestPlaces>()
		environment { config = io.ktor.server.config.MapApplicationConfig("ktor.test.throwOnException" to "false") }
		application {
			intercept(ApplicationCallPipeline.Setup) {
				call.request.headers[SENDER]?.let { call.mutableOriginConnectionPoint.remoteAddress = it }
			}
			module(
				ServerConfig(
					listen = ListenConfig(host = "127.0.0.1"),
					operations = OperationsConfig(allowed = allowed),
					cors = CorsConfig(allowedOrigins = listOf("*")),
					documentRequests = limits,
					auth = authConfig.takeIf { authenticated },
				),
				secrets,
			)
			getKoin().loadModules(
				listOf(
					module {
						single { DocumentOperationLimiter(maxConcurrent = 1) }
						single<SigningRepository> { mockk() }
						single<ArchivingRepository> { mockk() }
						single {
							ValidateDocumentUseCase(
								object : ValidationRepository {
									override suspend fun validateDocument(parameters: ValidationParameters) = validate()
								},
							)
						}
					},
				),
			)
			places.complete(getKoin().get())
		}
		startApplication()
		withTimeout(timeout) { block(places.await()) }
	}

	/** Post a document to [route] from [sender], whose body [body] writes. */
	suspend fun ApplicationTestBuilder.post(
		sender: String,
		route: String = "/api/v1/validate",
		token: String? = null,
		body: suspend ByteWriteChannel.() -> Unit = { writeStringUtf8(bodyStart + bodyEnd) },
	): HttpResponse = client.post(route) {
		header(SENDER, sender)
		token?.let { bearerAuth(it) }
		setBody(
			object : OutgoingContent.WriteChannelContent() {
				override val contentType = ContentType.MultiPart.FormData.withParameter("boundary", BOUNDARY)

				override suspend fun writeTo(channel: ByteWriteChannel) = channel.body()
			},
		)
	}

	/** A body that stops in the middle of its document until [finish] completes. */
	fun slowBody(finish: CompletableDeferred<Unit>): suspend ByteWriteChannel.() -> Unit = {
		writeStringUtf8(bodyStart)
		flush()
		finish.await()
		writeStringUtf8(bodyEnd)
	}

	/** A body that breaks off in the middle of its document once [broken] completes, as when its client hangs up. */
	fun brokenBody(broken: CompletableDeferred<Unit>): suspend ByteWriteChannel.() -> Unit = {
		writeStringUtf8(bodyStart)
		flush()
		broken.await()
		cancel(IOException("The connection broke"))
	}

	/** Check that the response refuses its request with [status], the code [error] and a `Retry-After`. */
	suspend fun HttpResponse.shouldRefuse(status: HttpStatusCode, error: String) {
		this.status shouldBe status
		headers[HttpHeaders.RetryAfter] shouldBe "10"
		Json.decodeFromString<ApiError>(bodyAsText()).error shouldBe error
	}

	/** An access token of the user [userId]. */
	fun token(userId: String): String = JwtSessionService(authConfig.session, jwtSecret).issue(
		AuthenticatedPrincipal(
			userId = userId,
			email = "$userId@example.com",
			displayName = null,
			providerName = "university",
			authTime = Clock.System.now(),
		),
	).shouldNotBeNull().token

	test("a client whose slow uploads hold its places is refused, while others are served until none is left") {
		withLimits(DocumentRequestsConfig(total = 3, perClient = 2)) { places ->
			val finish = CompletableDeferred<Unit>()
			coroutineScope {
				val uploads = List(2) { async { post(alice, body = slowBody(finish)) } }
				eventually(timeout) { places.placesByClient() shouldBe mapOf(addressKeyOf(alice) to 2) }

				post(alice).shouldRefuse(HttpStatusCode.TooManyRequests, "TOO_MANY_DOCUMENT_REQUESTS")
				post(bob).status shouldBe HttpStatusCode.OK

				val last = async { post(bob, body = slowBody(finish)) }
				eventually(timeout) {
					places.placesByClient() shouldBe mapOf(addressKeyOf(alice) to 2, addressKeyOf(bob) to 1)
				}
				post(carol).shouldRefuse(HttpStatusCode.ServiceUnavailable, "SERVER_BUSY")

				finish.complete(Unit)
				(uploads + last).awaitAll().map { it.status }.distinct() shouldBe listOf(HttpStatusCode.OK)
				places.placesByClient() shouldBe emptyMap()
				post(alice).status shouldBe HttpStatusCode.OK
			}
		}
	}

	test("a document that waits for its turn and one in work keep their places, and an answer gives one back") {
		val turns = List(3) { CompletableDeferred<Unit>() }
		var started = 0
		withLimits(
			DocumentRequestsConfig(total = 4, perClient = 2),
			validate = {
				turns[started++].await()
				report.right()
			},
		) { places ->
			coroutineScope {
				val answers = List(2) { async { post(alice) } }
				eventually(timeout) {
					started shouldBe 1
					places.placesByClient() shouldBe mapOf(addressKeyOf(alice) to 2)
				}
				post(alice).shouldRefuse(HttpStatusCode.TooManyRequests, "TOO_MANY_DOCUMENT_REQUESTS")

				turns[0].complete(Unit)
				eventually(timeout) { places.placesByClient() shouldBe mapOf(addressKeyOf(alice) to 1) }
				turns[1].complete(Unit)
				turns[2].complete(Unit)

				post(alice).status shouldBe HttpStatusCode.OK
				answers.awaitAll().map { it.status }.distinct() shouldBe listOf(HttpStatusCode.OK)
			}
		}
	}

	for (route in routes) {
		test("$route takes a place, and refuses a document when its client or everyone has none left") {
			withLimits(DocumentRequestsConfig(total = 2, perClient = 1)) { places ->
				coroutineScope {
					val held = launch { places.hold(addressKeyOf(alice)) { awaitCancellation() } }
					eventually(timeout) { places.placesByClient().keys shouldHaveSize 1 }
					post(alice, route).shouldRefuse(HttpStatusCode.TooManyRequests, "TOO_MANY_DOCUMENT_REQUESTS")

					val broken = CompletableDeferred<Unit>()
					val upload = async { post(bob, route, body = brokenBody(broken)) }
					eventually(timeout) {
						places.placesByClient() shouldBe mapOf(addressKeyOf(alice) to 1, addressKeyOf(bob) to 1)
					}
					post(carol, route).shouldRefuse(HttpStatusCode.ServiceUnavailable, "SERVER_BUSY")

					broken.complete(Unit)
					upload.await()
					held.cancel()
				}
			}
		}
	}

	test("signed-in users who share an address have places of their own") {
		withLimits(DocumentRequestsConfig(total = 4, perClient = 1), authenticated = true) { places ->
			coroutineScope {
				val finish = CompletableDeferred<Unit>()
				val upload = async { post(alice, token = token("alice"), body = slowBody(finish)) }
				eventually(timeout) {
					places.placesByClient() shouldBe
						mapOf(ClientKey.User(providerName = "university", userId = "alice") to 1)
				}

				post(bob, token = token("alice"))
					.shouldRefuse(HttpStatusCode.TooManyRequests, "TOO_MANY_DOCUMENT_REQUESTS")
				post(alice, token = token("bob")).status shouldBe HttpStatusCode.OK

				finish.complete(Unit)
				upload.await().status shouldBe HttpStatusCode.OK
			}
		}
	}

	test("a request refused for want of a sign-in, its operation or its query is told that, not that all is full") {
		val onlyValidation = setOf(AllowedOperation.VALIDATE)
		withLimits(DocumentRequestsConfig(total = 1), onlyValidation, authenticated = true) { places ->
			coroutineScope {
				val held = launch { places.hold(addressKeyOf(alice)) { awaitCancellation() } }
				eventually(timeout) { places.placesByClient().keys shouldHaveSize 1 }

				post(bob).status shouldBe HttpStatusCode.Unauthorized
				post(bob, "/api/v1/sign", token("bob")).status shouldBe HttpStatusCode.Forbidden
				post(bob, "/api/v1/validate?profile=strict", token("bob")).status shouldBe HttpStatusCode.BadRequest
				post(bob, token = token("bob")).shouldRefuse(HttpStatusCode.ServiceUnavailable, "SERVER_BUSY")

				held.cancel()
			}
		}
	}

	test("a place comes back when its request is refused later, fails or breaks off") {
		var outcome: () -> OperationResult<ValidationReport> = { report.right() }
		withLimits(DocumentRequestsConfig(total = 1), validate = { outcome() }) { places ->

			/** Check that [answer], which [clue] describes, has the status [expected] and leaves no place taken. */
			suspend fun ends(clue: String, expected: HttpStatusCode, answer: suspend () -> HttpResponse) {
				withClue(clue) {
					answer().status shouldBe expected
					places.placesByClient() shouldBe emptyMap()
				}
			}

			ends("answered", HttpStatusCode.OK) { post(alice) }
			ends("no file part", HttpStatusCode.BadRequest) { post(alice) { writeStringUtf8("--$BOUNDARY--\r\n") } }
			ends("a body that ends inside the file", HttpStatusCode.BadRequest) {
				post(alice) { writeStringUtf8(bodyStart) }
			}
			outcome = { ValidationError.InvalidDocument(text = LocalizableText.Literal("not a PDF")).left() }
			ends("a refused document", HttpStatusCode.BadRequest) { post(alice) }
			outcome = { error("a fault of the server") }
			ends("a fault", HttpStatusCode.InternalServerError) { post(alice) }

			coroutineScope {
				val broken = CompletableDeferred<Unit>()
				val upload = async { post(alice, body = brokenBody(broken)) }
				eventually(timeout) {
					places.placesByClient() shouldBe mapOf(addressKeyOf(alice) to 1)
					storedUploads(documentStart) shouldHaveSize 1
				}
				broken.complete(Unit)
				ends("an upload that breaks off", HttpStatusCode.InternalServerError) { upload.await() }
			}
			outcome = { report.right() }
			ends("answered again", HttpStatusCode.OK) { post(alice) }
			storedUploads(documentStart) shouldHaveSize 0
		}
	}
}) {
	companion object {

		/** Names the address the server is to take for a request's sender's. */
		private const val SENDER = "X-Test-Sender"

		/** Boundary of the multipart bodies the tests write. */
		private const val BOUNDARY = "omnisign-limit-test"
	}
}
