package cz.pizavo.omnisign

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.auth.SESSIONS_DB_FILE_PROPERTY
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.JwtAlgorithmType
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.SessionConfig
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import org.slf4j.LoggerFactory
import java.io.File
import java.security.KeyStore

/**
 * Verifies the order in which the server starts: a configuration it refuses, whatever is wrong with it, leaves the
 * trust folder and the sessions database untouched, an entry of the policy it cannot trust leaves the database
 * untouched, and a database it cannot open keeps the rest of the background work from starting.
 *
 * The background work is switched on here, as it is in production, for a server that only adds timestamps: such a one
 * warms up neither cards nor trusted lists, so all it starts is the clearing of the sessions database, which it opens
 * for that. The identity provider is a mock engine.
 */
class StartupOrderTest : FunSpec({

	val backgroundServices = "omnisign.backgroundServices"
	val idp = "https://idp.example"
	val document = """
		{"issuer":"$idp","authorization_endpoint":"$idp/authorize","token_endpoint":"$idp/token",
		 "userinfo_endpoint":"$idp/userinfo","jwks_uri":"$idp/jwks"}
	""".trimIndent()
	val provider = OidcProviderConfig(
		name = "idp",
		clientId = "client-id",
		discoveryUrl = "$idp/.well-known/openid-configuration",
		allowedEmailDomains = listOf("*"),
	)
	val auth = AuthConfig(
		enabled = true,
		providers = listOf(provider),
		oauthStateSecret = "oauth-state-secret-padded-to-at-least-64-bytes-for-hmac-nonce-key!".sensitive(),
	)
	val secrets = ServerSecrets(
		jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive(),
		tlsKeystorePassword = null,
		tlsPrivateKeyPassword = null,
		signingKeystorePassword = null,
		oidcClientSecrets = mapOf("idp" to "client-secret".sensitive()),
	)

	val policyDir = tempdir()
	policyDir.resolve("ca.der").writeBytes(
		KeyStore.getInstance("PKCS12").run {
			StartupOrderTest::class.java.getResourceAsStream("/e2e/signer.test.p12")
				.use { load(it, "test1234".toCharArray()) }
			getCertificateChain("key").last().encoded
		},
	)

	/** A policy file that has the server trust the certificate in [certificate]. */
	fun policyTrusting(certificate: String): File = policyDir.resolve("$certificate.yml").also {
		it.writeText(
			"""
			global:
			  validation:
			    trustedCertificates:
			      - path: $certificate
			        type: CA
			""".trimIndent(),
		)
	}

	val policy = policyTrusting("ca.der")

	/**
	 * How a server starts, with nothing wrong unless a test says otherwise.
	 *
	 * @property signIn Its `auth` block.
	 * @property known Its secrets.
	 * @property policyFile Its `signing.yml`.
	 * @property discovery What the identity provider answers when asked for its discovery document.
	 * @property discoveryStatus The status of that answer.
	 */
	class Start(
		val signIn: AuthConfig = auth,
		val known: ServerSecrets = secrets,
		val policyFile: File = policy,
		val discovery: String = document,
		val discoveryStatus: HttpStatusCode = HttpStatusCode.OK,
	)

	/** Start a server as [start] says over [trustDir] and [sessionsDb], with its background work on, and stop it. */
	fun run(start: Start, trustDir: File, sessionsDb: File) {
		val before = System.getProperty(backgroundServices)
		System.setProperty(backgroundServices, "on")
		System.setProperty(SESSIONS_DB_FILE_PROPERTY, sessionsDb.absolutePath)
		try {
			testApplication {
				application {
					module(
						ServerConfig(
							listen = ListenConfig(host = "127.0.0.1"),
							auth = start.signIn,
							operations = OperationsConfig(allowed = setOf(AllowedOperation.TIMESTAMP)),
							cors = CorsConfig(allowedOrigins = listOf("https://app.example.com")),
							signingConfigFile = start.policyFile.path,
							trustStoreDir = trustDir.path,
						),
						start.known,
						MockEngine {
							respond(
								start.discovery,
								start.discoveryStatus,
								headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
							)
						},
					)
				}
				startApplication()
			}
		} finally {
			System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
			if (before == null) {
				System.clearProperty(backgroundServices)
			} else {
				System.setProperty(backgroundServices, before)
			}
		}
	}

	/** Run [block] with the path of a sessions database that does not exist yet, and delete it afterwards. */
	fun withSessionsDb(block: (File) -> Unit) {
		val sessionsDb = File.createTempFile("startup-order-", ".db").also { it.delete() }
		try {
			block(sessionsDb)
		} finally {
			sessionsDb.delete()
			File("${sessionsDb.absolutePath}-journal").delete()
		}
	}

	/** What the server logs, down to DEBUG, while [block] runs. */
	fun logOf(block: () -> Unit): List<String> {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val server = LoggerFactory.getLogger("cz.pizavo.omnisign.Application") as Logger
		val level = server.level
		server.level = Level.DEBUG
		server.addAppender(appender)
		try {
			block()
		} finally {
			server.detachAppender(appender)
			server.level = level
		}
		return appender.list.map { it.formattedMessage }
	}

	/** Every message in the chain of causes of [failure]. */
	fun messagesOf(failure: Throwable): String =
		generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" / ")

	test("a server whose settings are in order fills its trust folder and opens its sessions database") {
		val trustDir = tempdir()
		withSessionsDb { sessionsDb ->
			val logged = logOf { run(Start(), trustDir, sessionsDb) }

			trustDir.list().orEmpty().toList().shouldNotBeEmpty()
			sessionsDb.exists() shouldBe true
			logged.filter { "skipping PKCS#11 warmup" in it } shouldHaveSize 1
		}
	}

	test("a server that refuses its sign-in settings changes neither its trust folder nor its sessions database") {
		val noUserInfo = """{"issuer":"$idp","authorization_endpoint":"$idp/authorize","token_endpoint":"$idp/token",
			"jwks_uri":"$idp/jwks"}"""
		val refused = mapOf(
			"OMNISIGN_JWT_SECRET must be at least 64 bytes" to
				Start(known = secrets.copy(jwtSecret = "s".repeat(63).sensitive())),
			"Algorithm ES256 is an asymmetric key-pair type" to
				Start(auth.copy(session = SessionConfig(algorithm = JwtAlgorithmType.ES256))),
			"auth.session.maxSessionSeconds is 0," to
				Start(auth.copy(session = SessionConfig(maxSessionSeconds = 0))),
			"auth.oauthStateSecret is required" to Start(auth.copy(oauthStateSecret = null)),
			"The discovery endpoint answered with HTTP 503" to
				Start(discoveryStatus = HttpStatusCode.ServiceUnavailable),
			"provider 'idp' has no UserInfo endpoint" to
				Start(auth.copy(providers = listOf(provider.copy(verifyIdToken = false))), discovery = noUserInfo),
		)
		refused.forEach { (reason, start) ->
			withClue(reason) {
				val trustDir = tempdir()
				withSessionsDb { sessionsDb ->
					val failure = shouldThrowAny { run(start, trustDir, sessionsDb) }

					messagesOf(failure) shouldContain reason
					trustDir.list().orEmpty().toList().shouldBeEmpty()
					sessionsDb.exists() shouldBe false
				}
			}
		}
	}

	test("a server that cannot trust an entry of its policy opens no sessions database") {
		withSessionsDb { sessionsDb ->
			val failure = shouldThrowAny { run(Start(policyFile = policyTrusting("gone.der")), tempdir(), sessionsDb) }

			messagesOf(failure) shouldContain "Trust reconcile failed to resolve trusted certificate gone.der"
			sessionsDb.exists() shouldBe false
		}
	}

	test("a server that cannot open its sessions database gets to none of its other background work") {
		val directory = tempfile("home-", ".txt").resolve("omnisign")
		val logged = logOf {
			val failure = shouldThrowAny { run(Start(), tempdir(), directory.resolve("sessions.db")) }
			messagesOf(failure) shouldContain "Cannot create ${directory.path}"
		}

		logged.filter { "PKCS#11" in it || "trusted-list" in it }.shouldBeEmpty()
	}
})
