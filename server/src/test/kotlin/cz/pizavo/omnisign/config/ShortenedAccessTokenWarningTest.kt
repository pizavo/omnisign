package cz.pizavo.omnisign.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.auth.SESSIONS_DB_FILE_PROPERTY
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.module
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.ktor.server.testing.*
import org.slf4j.LoggerFactory

/**
 * Unit tests for [shortenedAccessTokenWarning], and a check that a server whose access tokens are meant to outlast
 * their sessions starts and logs the warning once.
 */
class ShortenedAccessTokenWarningTest : FunSpec({

	val twelveHours = AuthConfig(enabled = true, session = SessionConfig(tokenExpirySeconds = 43_200))
	val warning = "⚠️  auth.session.tokenExpirySeconds is 43200, but access tokens end with their session at the " +
		"latest, auth.session.maxSessionSeconds after the sign-in, which is 28800. If clients that cannot refresh " +
		"need their tokens for longer, raise maxSessionSeconds to 43200 as well."

	test("names both settings and the one to raise when access tokens are meant to outlast their session") {
		shortenedAccessTokenWarning(twelveHours) shouldBe warning
	}

	test("says nothing while access tokens last no longer than their session, or sign-in is off") {
		shortenedAccessTokenWarning(AuthConfig(enabled = true)).shouldBeNull()
		shortenedAccessTokenWarning(
			twelveHours.copy(session = twelveHours.session.copy(maxSessionSeconds = 43_200)),
		).shouldBeNull()
		shortenedAccessTokenWarning(twelveHours.copy(enabled = false)).shouldBeNull()
		shortenedAccessTokenWarning(null).shouldBeNull()
	}

	test("a server whose access tokens are meant to outlast their sessions starts, and logs the warning once") {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val server = LoggerFactory.getLogger("cz.pizavo.omnisign.Application") as Logger
		val secrets = ServerSecrets(
			jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive(),
			tlsKeystorePassword = null,
			tlsPrivateKeyPassword = null,
			signingKeystorePassword = null,
			oidcClientSecrets = emptyMap(),
		)
		val config = ServerConfig(
			listen = ListenConfig(host = "127.0.0.1"),
			auth = twelveHours,
			cors = CorsConfig(allowedOrigins = listOf("*")),
		)
		System.setProperty(SESSIONS_DB_FILE_PROPERTY, tempdir().resolve("sessions.db").absolutePath)
		server.addAppender(appender)
		try {
			testApplication {
				application { module(config, secrets) }
				startApplication()
			}
		} finally {
			server.detachAppender(appender)
			System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
		}

		appender.list.filter { "tokenExpirySeconds" in it.formattedMessage }
			.map { it.level to it.formattedMessage } shouldBe listOf(Level.WARN to warning)
	}
})
