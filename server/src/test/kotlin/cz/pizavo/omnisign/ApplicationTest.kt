package cz.pizavo.omnisign

import cz.pizavo.omnisign.api.model.responses.HealthResponse
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.DocumentRequestsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.OutboundProxyConfig
import cz.pizavo.omnisign.config.RateLimitConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.TlsConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json

/**
 * Verifies the Ktor application module bootstraps correctly and system routes respond, that the plugins
 * which free the server of what a client leaves unread stand around all others, and that the module
 * refuses to start with a `tls` block whose protocol versions the server cannot offer, or with a
 * `rateLimiting` zone that would refuse every request or limit none, or with a `documentRequests` limit
 * that would refuse every document, or with an `outboundProxy` block it cannot use.
 */
class ApplicationTest : FunSpec({

	test("health endpoint responds with ok status") {
		testApplication {
			application {
				module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*"))))
			}
			val response = client.get("/api/v1/health")
			response.status shouldBe HttpStatusCode.OK

			val body = Json.decodeFromString<HealthResponse>(response.bodyAsText())
			body.status shouldBe "ok"
		}
	}

	test("unknown endpoint returns 404") {
		testApplication {
			application {
				module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*"))))
			}
			val response = client.get("/api/v1/nonexistent")
			response.status shouldBe HttpStatusCode.NotFound
		}
	}

	test("unread answers are given up and unread bodies discarded around everything else a request goes through") {
		testApplication {
			lateinit var phases: List<String>
			application {
				module(
					ServerConfig(
						listen = ListenConfig(host = "127.0.0.1"),
						cors = CorsConfig(allowedOrigins = listOf("*")),
					),
				)
				phases = items.map { it.name }
			}
			startApplication()

			phases.take(2) shouldBe listOf("UnreadAnswers", "UnreadBodies")
		}
	}

	test("the module refuses to start when tls.enabledProtocols lists no version or one the server does not offer") {
		val secrets = ServerSecrets(
			jwtSecret = null,
			tlsKeystorePassword = Sensitive("unused"),
			tlsPrivateKeyPassword = null,
			signingKeystorePassword = null,
			oidcClientSecrets = emptyMap(),
		)
		for (protocols in listOf(emptyList<String>(), listOf("TLSv1.1"))) {
			val config = ServerConfig(
				listen = ListenConfig(host = "127.0.0.1"),
				cors = CorsConfig(allowedOrigins = listOf("*")),
				tls = TlsConfig(keystorePath = "unused.p12", enabledProtocols = protocols),
			)
			val ex = shouldThrow<IllegalArgumentException> {
				testApplication {
					application { module(config, secrets) }
					startApplication()
				}
			}
			ex.message!! shouldContain "tls.enabledProtocols"
		}
	}

	test("the module refuses to start when a rateLimiting zone's limit or refill period is 0 or less") {
		val secrets = ServerSecrets(
			jwtSecret = null,
			tlsKeystorePassword = null,
			tlsPrivateKeyPassword = null,
			signingKeystorePassword = null,
			oidcClientSecrets = emptyMap(),
		)
		val zones = mapOf(
			"rateLimiting.auth.limit" to
				RateLimitConfig(auth = RateLimitConfig.Zone(limit = 0, refillPeriodSeconds = 60)),
			"rateLimiting.api.refillPeriodSeconds" to
				RateLimitConfig(api = RateLimitConfig.Zone(limit = 200, refillPeriodSeconds = 0)),
		)
		for ((key, rateLimiting) in zones) {
			val config = ServerConfig(
				listen = ListenConfig(host = "127.0.0.1"),
				cors = CorsConfig(allowedOrigins = listOf("*")),
				rateLimiting = rateLimiting,
			)
			val ex = shouldThrow<IllegalArgumentException> {
				testApplication {
					application { module(config, secrets) }
					startApplication()
				}
			}
			ex.message!! shouldContain key
		}
	}

	test("the module refuses to start when a documentRequests limit is 0") {
		val secrets = ServerSecrets(
			jwtSecret = null,
			tlsKeystorePassword = null,
			tlsPrivateKeyPassword = null,
			signingKeystorePassword = null,
			oidcClientSecrets = emptyMap(),
		)
		val config = ServerConfig(
			listen = ListenConfig(host = "127.0.0.1"),
			cors = CorsConfig(allowedOrigins = listOf("*")),
			documentRequests = DocumentRequestsConfig(total = 0),
		)
		val ex = shouldThrow<IllegalArgumentException> {
			testApplication {
				application { module(config, secrets) }
				startApplication()
			}
		}
		ex.message!! shouldContain "documentRequests.total"
	}

	test("the module refuses to start when the outboundProxy block holds a host it cannot use") {
		val secrets = ServerSecrets(
			jwtSecret = null,
			tlsKeystorePassword = null,
			tlsPrivateKeyPassword = null,
			signingKeystorePassword = null,
			oidcClientSecrets = emptyMap(),
		)
		val config = ServerConfig(
			listen = ListenConfig(host = "127.0.0.1"),
			cors = CorsConfig(allowedOrigins = listOf("*")),
			outboundProxy = OutboundProxyConfig(host = "http://proxy.example", port = 3128),
		)

		val ex = shouldThrow<IllegalArgumentException> {
			testApplication {
				application { module(config, secrets) }
				startApplication()
			}
		}

		ex.message!! shouldContain "outboundProxy.host"
	}
})
