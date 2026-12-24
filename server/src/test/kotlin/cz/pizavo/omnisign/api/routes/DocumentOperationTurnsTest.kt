package cz.pizavo.omnisign.api.routes

import arrow.core.right
import cz.pizavo.omnisign.api.ClientKey
import cz.pizavo.omnisign.api.DocumentOperationLimiter
import cz.pizavo.omnisign.api.addressKeyOf
import cz.pizavo.omnisign.auth.AuthenticatedPrincipal
import cz.pizavo.omnisign.auth.JwtSessionService
import cz.pizavo.omnisign.auth.SESSIONS_DB_FILE_PROPERTY
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.DocumentTimestampInfo
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.repository.ValidationRepository
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.GetDocumentTimestampInfoUseCase
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.module
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.testing.*
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Verifies that each route that works on a document takes its turn for the client that sent the request: on a server
 * that works on one document at a time, a second client's document comes next, before those the first client has
 * waiting.
 *
 * Without authentication, two addresses of one IPv6 /64 network are one client. With it, a user is one client from any
 * address, and two users who share an address are two.
 *
 * The use cases run over mocks that note the document they were given and block until the test lets them go. Ktor's
 * test engine reports every peer as `localhost`, so each request names in a header the address the server is to take
 * for its sender's.
 */
class DocumentOperationTurnsTest : FunSpec({

	val senderHeader = "X-Test-Sender"
	val timeout = 30.seconds
	val routes = listOf("/api/v1/validate", "/api/v1/sign", "/api/v1/timestamp", "/api/v1/timestamp/inspect")

	val jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive()
	val authConfig = AuthConfig(enabled = true, providers = emptyList())
	val openServer = ServerConfig(
		listen = ListenConfig(host = "127.0.0.1"),
		operations = OperationsConfig(allowed = AllowedOperation.entries.toSet()),
		cors = CorsConfig(allowedOrigins = listOf("*")),
	)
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

	/** The use cases of the document routes, each of which hands the content of its document to [work] and succeeds. */
	fun useCases(work: suspend (ByteArray) -> Unit) = module {
		single {
			ValidateDocumentUseCase(
				mockk<ValidationRepository> {
					coEvery { validateDocument(any()) } coAnswers {
						work(firstArg<ValidationParameters>().inputBytes)
						ValidationReport(
							documentName = "document.pdf",
							validationTime = Instant.parse("2026-01-01T00:00:00Z"),
							overallResult = ValidationResult.NO_SIGNATURES,
							signatures = emptyList(),
						).right()
					}
				},
			)
		}
		single {
			SignDocumentUseCase(
				mockk<SigningRepository> {
					coEvery { signDocument(any()) } coAnswers {
						work(firstArg<SigningParameters>().inputBytes)
						SigningResult(
							outputBytes = ByteArray(1),
							outputName = "signed.pdf",
							signatureId = "S-1",
							signatureLevel = "PAdES-BASELINE-B",
						).right()
					}
				},
			)
		}
		val archivingRepository = mockk<ArchivingRepository> {
			coEvery { extendDocument(any()) } coAnswers {
				work(firstArg<ArchivingParameters>().inputBytes)
				ArchivingResult(
					outputBytes = ByteArray(1),
					outputName = "extended.pdf",
					newSignatureLevel = "PAdES-BASELINE-LTA",
					achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
				).right()
			}
			coEvery { getDocumentTimestampInfo(any(), any()) } coAnswers {
				work(firstArg())
				DocumentTimestampInfo(hasDocumentTimestamp = false, containsLtData = false).right()
			}
		}
		single { ExtendDocumentUseCase(archivingRepository) }
		single { GetDocumentTimestampInfoUseCase(archivingRepository) }
	}

	/** An access token of the user [userId] signed in through [provider]. */
	fun token(userId: String, provider: String): String = JwtSessionService(authConfig.session, jwtSecret).issue(
		AuthenticatedPrincipal(
			userId = userId,
			email = "$userId@example.com",
			displayName = null,
			providerName = provider,
			authTime = Clock.System.now(),
		),
	).shouldNotBeNull().token

	/**
	 * Run [serverConfig] with one turn for documents in all. Post to [route] a document of a first client, which gets
	 * the turn, then two more of its documents and one of a second client, each once the limiter counts the one
	 * before, and check that the second client's document comes next. [first] and [second] add to a request what tells
	 * its client apart, given the number of the request, and [firstKey] and [secondKey] are whom the limiter has to
	 * count the requests against.
	 */
	fun secondClientComesNext(
		route: String,
		serverConfig: ServerConfig,
		first: HttpRequestBuilder.(Int) -> Unit,
		firstKey: ClientKey,
		second: HttpRequestBuilder.(Int) -> Unit,
		secondKey: ClientKey,
	) = testApplication {
		val limiter = DocumentOperationLimiter(maxConcurrent = 1)
		val started = Channel<String>(Channel.UNLIMITED)
		val release = CompletableDeferred<Unit>()
		application {
			intercept(ApplicationCallPipeline.Setup) {
				call.request.headers[senderHeader]?.let { call.mutableOriginConnectionPoint.remoteAddress = it }
			}
			module(serverConfig, secrets)
			getKoin().loadModules(
				listOf(
					module { single { limiter } },
					useCases { document ->
						started.send(document.decodeToString())
						release.await()
					},
				),
			)
		}

		/** Post [document] to [route] as the client [identify] makes of the request, and return the answer's status. */
		suspend fun post(document: String, identify: HttpRequestBuilder.() -> Unit): HttpStatusCode =
			client.post(route) {
				identify()
				setBody(
					MultiPartFormDataContent(
						formData {
							append("file", document.encodeToByteArray(), Headers.build {
								append(HttpHeaders.ContentDisposition, "filename=\"document.pdf\"")
								append(HttpHeaders.ContentType, ContentType.Application.Pdf.toString())
							})
							append("signatureLevel", "PADES_BASELINE_B")
						},
					),
				)
			}.status

		withTimeout(timeout) {
			coroutineScope {
				val answers = (1..3).map { number ->
					async { post("first $number") { first(number) } }.also {
						eventually(timeout) { limiter.operationsByClient() shouldBe mapOf(firstKey to number) }
					}
				} + async { post("second") { second(1) } }.also {
					eventually(timeout) { limiter.operationsByClient() shouldBe mapOf(firstKey to 3, secondKey to 1) }
				}
				release.complete(Unit)

				answers.awaitAll().distinct() shouldBe listOf(HttpStatusCode.OK)
				List(4) { started.receive() } shouldBe listOf("first 1", "second", "first 2", "first 3")
				limiter.operationsByClient() shouldBe emptyMap()
			}
		}
	}

	for (route in routes) {
		test("$route gives another network's document its turn before the queue of one network") {
			secondClientComesNext(
				route,
				openServer,
				first = { number -> header(senderHeader, "2001:db8:0:1::$number") },
				firstKey = addressKeyOf("2001:db8:0:1::"),
				second = { header(senderHeader, "2001:db8:0:2::1") },
				secondKey = addressKeyOf("2001:db8:0:2::"),
			)
		}

		test("$route gives another user's document its turn before the queue of one user, whatever their addresses") {
			val alice = token("alice", "university")
			val sameNameElsewhere = token("alice", "partner")
			secondClientComesNext(
				route,
				openServer.copy(auth = authConfig),
				first = { number ->
					header(senderHeader, "192.0.2.$number")
					bearerAuth(alice)
				},
				firstKey = ClientKey.User(providerName = "university", userId = "alice"),
				second = {
					header(senderHeader, "192.0.2.1")
					bearerAuth(sameNameElsewhere)
				},
				secondKey = ClientKey.User(providerName = "partner", userId = "alice"),
			)
		}
	}
})
