package cz.pizavo.omnisign.api.routes

import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.domain.usecase.ListCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.ListKeystoreCertificatesUseCase
import cz.pizavo.omnisign.module
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import org.slf4j.LoggerFactory

/**
 * Verifies that `GET /api/v1/certificates` keeps the reason a token failed for the server's log, and
 * sends it to the client in development mode alone.
 *
 * Token discovery is a mocked [ListCertificatesUseCase], and mocks stand in for the listing of a
 * keystore and the [TokenService] too, all in place before the first request, so the spec neither
 * depends on nor touches the tokens, certificate stores and smart cards of the machine it runs on.
 */
class CertificateWarningDetailsTest : FunSpec({

	val warnings = listOf("Seal", "Card").map { name ->
		TokenDiscoveryWarning(
			tokenId = "pkcs11-$name",
			tokenName = name,
			message = LocalizableText.Literal("/opt/vendor/lib$name.so could not be loaded"),
			details = "CKR_DEVICE_ERROR",
		)
	}

	/**
	 * The answer of a server, in [development] mode or not, whose token discovery reports [warnings],
	 * and what its certificate route logs of them meanwhile.
	 */
	fun answer(development: Boolean): Pair<String, List<ILoggingEvent>> {
		val discovery = mockk<ListCertificatesUseCase>()
		coEvery { discovery(promptForLocked = false) } returns
			CertificateDiscoveryResult(certificates = emptyList(), tokenWarnings = warnings).right()
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val routes = LoggerFactory.getLogger("cz.pizavo.omnisign.api.routes") as Logger
		lateinit var body: String
		routes.addAppender(appender)
		try {
			testApplication {
				application {
					module(
						ServerConfig(
							listen = ListenConfig(host = "127.0.0.1"),
							development = development,
							operations = OperationsConfig(allowed = setOf(AllowedOperation.SIGN)),
							cors = CorsConfig(allowedOrigins = listOf("*")),
						),
						ServerSecrets(
							jwtSecret = null,
							tlsKeystorePassword = null,
							tlsPrivateKeyPassword = null,
							signingKeystorePassword = null,
							oidcClientSecrets = emptyMap(),
						),
					)
					getKoin().loadModules(
						listOf(
							module {
								single<TokenService> { mockk() }
								single { discovery }
								single<ListKeystoreCertificatesUseCase> { mockk() }
							},
						),
					)
				}
				val response = client.get("/api/v1/certificates")
				response.status shouldBe HttpStatusCode.OK
				body = response.bodyAsText()
			}
		} finally {
			routes.detachAppender(appender)
		}
		return body to appender.list.toList()
	}

	/** The warnings of the listing that [body] holds. */
	fun warningsIn(body: String): List<TokenDiscoveryWarning> =
		Json.decodeFromString<CertificateDiscoveryResult>(body).tokenWarnings

	/** The lines the log is to hold: one for each of [warnings], with its reason. */
	val lines = listOf("Seal", "Card").map { name ->
		"The certificates of the token '$name' (pkcs11-$name) could not be listed: " +
			"/opt/vendor/lib$name.so could not be loaded: CKR_DEVICE_ERROR"
	}

	test("a client learns which tokens failed, and the log alone says why, once for each") {
		val (body, logged) = answer(development = false)

		body shouldNotContain "/opt/vendor"
		body shouldNotContain "CKR_DEVICE_ERROR"
		warningsIn(body) shouldContainExactly warnings.map {
			it.copy(
				message = LocalizableText.of(MessageKey.SIGNING_LOAD_CERTS_FROM_TOKEN_FAILED, it.tokenName),
				details = null,
			)
		}
		logged.map { it.level to it.formattedMessage } shouldContainExactly lines.map { Level.WARN to it }
	}

	test("in development mode the client gets the reason too, and the log keeps it") {
		val (body, logged) = answer(development = true)

		warningsIn(body) shouldContainExactly warnings
		logged.map { it.formattedMessage } shouldContainExactly lines
	}
})
