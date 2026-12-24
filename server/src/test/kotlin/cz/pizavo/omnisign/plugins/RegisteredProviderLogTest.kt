package cz.pizavo.omnisign.plugins

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.auth.SESSIONS_DB_FILE_PROPERTY
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.module
import cz.pizavo.omnisign.resolveExternalUrl
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Verifies that the line the server logs for each identity provider it registers shows the redirect address without
 * the credentials that the configured public address of the server may hold, and otherwise as it is.
 *
 * The identity provider is a mock engine, and the server's public address is mocked, as it comes from the environment.
 */
class RegisteredProviderLogTest : FunSpec({

	val externalUrl = "cz.pizavo.omnisign.ExternalUrlKt"
	val secrets = ServerSecrets(
		jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive(),
		tlsKeystorePassword = null,
		tlsPrivateKeyPassword = null,
		signingKeystorePassword = null,
		oidcClientSecrets = mapOf("idp" to "client-secret".sensitive()),
	)
	val config = ServerConfig(
		listen = ListenConfig(host = "127.0.0.1"),
		auth = AuthConfig(
			enabled = true,
			providers = listOf(
				OidcProviderConfig(
					name = "idp",
					clientId = "client-id",
					discoveryUrl = "https://idp.example/.well-known/openid-configuration",
					allowedEmailDomains = listOf("*"),
				),
			),
			oauthStateSecret = "oauth-state-secret-padded-to-at-least-64-bytes-for-hmac-nonce-key!".sensitive(),
		),
		operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
		cors = CorsConfig(allowedOrigins = listOf("https://app.example.com")),
	)
	lateinit var sessionsDb: File

	beforeTest {
		sessionsDb = File.createTempFile("registered-provider-", ".db").also { it.delete() }
		System.setProperty(SESSIONS_DB_FILE_PROPERTY, sessionsDb.absolutePath)
	}

	afterTest {
		System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
		sessionsDb.delete()
		File("${sessionsDb.absolutePath}-journal").delete()
	}

	/** Answers as the identity provider, whose discovery document is all it is asked for. */
	fun identityProvider() = MockEngine {
		respond(
			"""
			{"issuer":"https://idp.example","authorization_endpoint":"https://idp.example/authorize",
			 "token_endpoint":"https://idp.example/token","jwks_uri":"https://idp.example/jwks",
			 "userinfo_endpoint":"https://idp.example/userinfo"}
			""".trimIndent(),
			headers = headersOf(HttpHeaders.ContentType, "application/json"),
		)
	}

	/** The redirect address in the line a server reached at [address] logs for the provider it registers. */
	fun redirectLoggedAt(address: String): String {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.plugins") as Logger
		val previousLevel = logger.level
		mockkStatic(externalUrl)
		every { resolveExternalUrl(any(), any()) } returns address
		logger.level = Level.INFO
		logger.addAppender(appender)
		try {
			testApplication {
				application { module(config, secrets, identityProvider()) }
				startApplication()
			}
		} finally {
			logger.detachAppender(appender)
			logger.level = previousLevel
			unmockkStatic(externalUrl)
		}
		return appender.list.map { it.formattedMessage }.single { "Registered OIDC provider 'idp'" in it }
			.substringAfter("redirect: ").substringBefore(" — ")
	}

	test("the redirect address is logged without the credentials in the server's public address") {
		redirectLoggedAt("https://user:secret@host/path") shouldBe "https://...@host/path/auth/callback/idp"
		redirectLoggedAt("https://host/path?key=token#x") shouldBe "https://host/path?..."
	}

	test("the redirect address of a plain public address is logged whole") {
		redirectLoggedAt("https://sign.example.com") shouldBe "https://sign.example.com/auth/callback/idp"
	}
})
