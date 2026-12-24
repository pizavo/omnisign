package cz.pizavo.omnisign.api.routes

import cz.pizavo.omnisign.api.model.responses.CapabilitiesResponse
import cz.pizavo.omnisign.api.model.responses.CreditsResponse
import cz.pizavo.omnisign.api.model.responses.HealthResponse
import cz.pizavo.omnisign.auth.AuthenticatedPrincipal
import cz.pizavo.omnisign.auth.JwtSessionService
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.HstsConfig
import cz.pizavo.omnisign.config.JwtAlgorithmType
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ProxyConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.SessionConfig
import cz.pizavo.omnisign.config.TlsConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.module
import cz.pizavo.omnisign.serverReleaseVersion
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.serialization.json.Json
import kotlin.io.path.writeText
import kotlin.time.Clock

/**
 * Integration tests for [systemRoutes]: health check, capabilities, security headers,
 * and correlation-ID propagation. The routes answer whatever `Authorization` header they are sent, and
 * one the server cannot use counts as none. With direct TLS, plain HTTP is answered only for the health check,
 * every other request, a CORS preflight included, being redirected to HTTPS, and
 * `Strict-Transport-Security` goes only on responses over TLS; behind a reverse proxy neither applies.
 */
class SystemRoutesTest : FunSpec({

    val json = Json { ignoreUnknownKeys = true }
    val jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive()
    val authConfig = AuthConfig(
        enabled = true,
        providers = emptyList(),
        session = SessionConfig(
            algorithm = JwtAlgorithmType.HS512,
            issuer = "omnisign",
            audience = "omnisign-api",
            tokenExpirySeconds = 3600,
        ),
    )
    val authSecrets = ServerSecrets(
        jwtSecret = jwtSecret,
        tlsKeystorePassword = null,
        tlsPrivateKeyPassword = null,
        signingKeystorePassword = null,
        oidcClientSecrets = emptyMap(),
    )
    val signingConfig = tempdir().toPath().resolve("signing.yml").also { path ->
        path.writeText(
            """
            profiles:
              inline:
                - name: fast
                  hashAlgorithm: SHA256
                - name: strict
                  hashAlgorithm: SHA512
            """.trimIndent(),
        )
    }

    test("GET /api/v1/health returns 200") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val response = client.get("/api/v1/health")
            response.status shouldBe HttpStatusCode.OK
        }
    }

    test("responses include X-Content-Type-Options: nosniff") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val response = client.get("/api/v1/health")
            response.headers["X-Content-Type-Options"] shouldBe "nosniff"
        }
    }

    test("responses include X-Frame-Options: DENY") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val response = client.get("/api/v1/health")
            response.headers["X-Frame-Options"] shouldBe "DENY"
        }
    }

    test("responses include Referrer-Policy") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val response = client.get("/api/v1/health")
            response.headers["Referrer-Policy"] shouldBe "strict-origin-when-cross-origin"
        }
    }

    test("X-Request-Id is generated and echoed when not provided") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val response = client.get("/api/v1/health")
            response.headers[HttpHeaders.XRequestId].shouldNotBeNull()
        }
    }

    test("X-Request-Id from request is echoed back in the response") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val id = "my-correlation-id-123"
            val response = client.get("/api/v1/health") {
                header(HttpHeaders.XRequestId, id)
            }
            response.headers[HttpHeaders.XRequestId] shouldBe id
        }
    }

    test("X-Request-Id at the 64-character length boundary is accepted and echoed back") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val id = "a".repeat(64)
            val response = client.get("/api/v1/health") {
                header(HttpHeaders.XRequestId, id)
            }
            response.headers[HttpHeaders.XRequestId] shouldBe id
        }
    }

    test("X-Request-Id longer than 64 characters is rejected and replaced with a server-generated ID") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val oversized = "a".repeat(65)
            val response = client.get("/api/v1/health") {
                header(HttpHeaders.XRequestId, oversized)
            }
            val echoed = response.headers[HttpHeaders.XRequestId]
            echoed.shouldNotBeNull()
            (echoed == oversized) shouldBe false
        }
    }

    test("GET /api/v1/capabilities returns authEnabled false when auth not configured") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), auth = null, operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val response = client.get("/api/v1/capabilities")
            response.status shouldBe HttpStatusCode.OK
            val body = json.decodeFromString<CapabilitiesResponse>(response.bodyAsText())
            body.authEnabled shouldBe false
        }
    }

    test("GET /api/v1/capabilities returns authEnabled true when auth is configured and enabled") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), auth = authConfig, operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*"))), authSecrets) }
            val response = client.get("/api/v1/capabilities")
            response.status shouldBe HttpStatusCode.OK
            val body = json.decodeFromString<CapabilitiesResponse>(response.bodyAsText())
            body.authEnabled shouldBe true
        }
    }

    test("GET /api/v1/capabilities hides the profile names from unauthenticated callers when auth enabled") {
        testApplication {
            application {
                module(
                    ServerConfig(
                        listen = ListenConfig(host = "127.0.0.1"),
                        auth = authConfig,
                        operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
                        cors = CorsConfig(allowedOrigins = listOf("*")),
                        signingConfigFile = signingConfig.toString(),
                    ),
                    authSecrets,
                )
            }
            val response = client.get("/api/v1/capabilities")
            response.status shouldBe HttpStatusCode.OK
            val body = json.decodeFromString<CapabilitiesResponse>(response.bodyAsText())
            body.profiles.shouldBeEmpty()
        }
    }

    test("GET /api/v1/capabilities returns the profile names to authenticated callers when auth enabled") {
        testApplication {
            application {
                module(
                    ServerConfig(
                        listen = ListenConfig(host = "127.0.0.1"),
                        auth = authConfig,
                        operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
                        cors = CorsConfig(allowedOrigins = listOf("*")),
                        signingConfigFile = signingConfig.toString(),
                    ),
                    authSecrets,
                )
            }

            val jwtService = JwtSessionService(authConfig.session, jwtSecret)
            val token = jwtService.issue(
                AuthenticatedPrincipal(
                    userId = "u1",
                    email = "user@example.com",
                    displayName = null,
                    providerName = "test",
                    authTime = kotlin.time.Clock.System.now(),
                ),
            ).shouldNotBeNull().token

            val response = client.get("/api/v1/capabilities") {
                bearerAuth(token)
            }
            response.status shouldBe HttpStatusCode.OK
            val body = json.decodeFromString<CapabilitiesResponse>(response.bodyAsText())
            body.authEnabled shouldBe true
            body.profiles shouldContainExactlyInAnyOrder listOf("fast", "strict")
        }
    }

    test("GET /api/v1/capabilities returns the profile names to every caller when auth is not enabled") {
        testApplication {
            application {
                module(
                    ServerConfig(
                        listen = ListenConfig(host = "127.0.0.1"),
                        operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
                        cors = CorsConfig(allowedOrigins = listOf("*")),
                        signingConfigFile = signingConfig.toString(),
                    ),
                )
            }
            val response = client.get("/api/v1/capabilities")
            response.status shouldBe HttpStatusCode.OK
            val body = json.decodeFromString<CapabilitiesResponse>(response.bodyAsText())
            body.profiles shouldContainExactlyInAnyOrder listOf("fast", "strict")
        }
    }

    /** A token of [authConfig]'s sessions that expires [expirySeconds] from now, signed with [secret]. */
    fun sessionToken(expirySeconds: Long = 3600, secret: Sensitive<String> = jwtSecret): String =
        JwtSessionService(authConfig.session.copy(tokenExpirySeconds = expirySeconds), secret).issue(
            AuthenticatedPrincipal(
                userId = "u1",
                email = "user@example.com",
                displayName = null,
                providerName = "test",
                authTime = Clock.System.now(),
            ),
        ).shouldNotBeNull().token

    val foreignSecret = "another-secret-padded-to-at-least-64-bytes-for-hs512-to-accept-it!!!!".sensitive()
    val unusableHeaders = listOf(
        "Basic dXNlcjpwYXNzd29yZA==",
        "Bearer not-a-jwt",
        "Bearer bnVsbA.e30.c2ln",
        "Bearer ${sessionToken(expirySeconds = -60)}",
        "Bearer ${sessionToken(secret = foreignSecret)}",
        "Bearer",
        "Bearer ",
        "Digest username=",
        ", ,",
    )

    test("the public routes answer whatever Authorization header they are sent, with auth on and off") {
        for (auth in listOf(authConfig, null)) {
            testApplication {
                application {
                    module(
                        ServerConfig(
                            listen = ListenConfig(host = "127.0.0.1"),
                            auth = auth,
                            operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
                            cors = CorsConfig(allowedOrigins = listOf("*")),
                            signingConfigFile = signingConfig.toString(),
                        ),
                        if (auth == null) authSecrets.copy(jwtSecret = null) else authSecrets,
                    )
                }
                for (header in unusableHeaders) {
                    withClue("Authorization: $header, auth ${if (auth == null) "off" else "on"}") {
                        for (path in listOf(HEALTH_PATH, "/api/v1/credits", "/api/v1/capabilities")) {
                            val response = client.get(path) { header(HttpHeaders.Authorization, header) }
                            withClue(path) { response.status shouldBe HttpStatusCode.OK }
                        }
                        val response = client.get("/api/v1/capabilities") { header(HttpHeaders.Authorization, header) }
                        val capabilities = json.decodeFromString<CapabilitiesResponse>(response.bodyAsText())
                        capabilities.authEnabled shouldBe (auth != null)
                        capabilities.profiles shouldContainExactlyInAnyOrder
                            if (auth == null) listOf("fast", "strict") else emptyList()
                    }
                }
            }
        }
    }

    test("GET /api/v1/capabilities takes a valid token whichever way the scheme is written") {
        testApplication {
            application {
                module(
                    ServerConfig(
                        listen = ListenConfig(host = "127.0.0.1"),
                        auth = authConfig,
                        operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
                        cors = CorsConfig(allowedOrigins = listOf("*")),
                        signingConfigFile = signingConfig.toString(),
                    ),
                    authSecrets,
                )
            }
            val token = sessionToken()
            for (header in listOf("Bearer $token", "bearer $token", "Bearer  $token ")) {
                val response = client.get("/api/v1/capabilities") { header(HttpHeaders.Authorization, header) }
                withClue(header.substringBefore(' ')) {
                    json.decodeFromString<CapabilitiesResponse>(response.bodyAsText()).profiles
                        .shouldContainExactlyInAnyOrder("fast", "strict")
                }
            }
        }
    }

    test("GET /api/v1/health returns poweredBy OmniSign and no organization name by default") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val response = client.get("/api/v1/health")
            val body = json.decodeFromString<HealthResponse>(response.bodyAsText())
            body.poweredBy shouldBe "OmniSign"
            body.organizationName shouldBe null
        }
    }

    test("GET /api/v1/health reports dev when run from compiled classes, not the version of Ktor's JAR") {
        testApplication {
            application {
                module(
                    ServerConfig(
                        listen = ListenConfig(host = "127.0.0.1"),
                        operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
                        cors = CorsConfig(allowedOrigins = listOf("*")),
                    ),
                )
            }
            val body = json.decodeFromString<HealthResponse>(client.get("/api/v1/health").bodyAsText())
            body.version shouldBe "dev"
        }
    }

    test("GET /api/v1/health surfaces the configured operator organization name") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), organizationName = "Microsoft", operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val response = client.get("/api/v1/health")
            val body = json.decodeFromString<HealthResponse>(response.bodyAsText())
            body.organizationName shouldBe "Microsoft"
            body.poweredBy shouldBe "OmniSign"
        }
    }

    test("GET /api/v1/capabilities surfaces poweredBy and the configured operator organization name") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), organizationName = "Microsoft", auth = null, operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val response = client.get("/api/v1/capabilities")
            val body = json.decodeFromString<CapabilitiesResponse>(response.bodyAsText())
            body.organizationName shouldBe "Microsoft"
            body.poweredBy shouldBe "OmniSign"
        }
    }

    test("GET /api/v1/capabilities reports whether the CORS settings let a web app send credentials") {
        for (allowCredentials in listOf(true, false)) {
            testApplication {
                val config = ServerConfig(
                    listen = ListenConfig(host = "127.0.0.1"),
                    operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
                    cors = CorsConfig(
                        allowedOrigins = listOf("https://app.example"),
                        allowCredentials = allowCredentials,
                    ),
                )
                application { module(config) }
                val response = client.get("/api/v1/capabilities")
                val body = json.decodeFromString<CapabilitiesResponse>(response.bodyAsText())
                withClue("allowCredentials = $allowCredentials") {
                    body.corsAllowsCredentials shouldBe allowCredentials
                }
            }
        }
    }

    test("GET /api/v1/capabilities publishes a blank operator organization name as null") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), organizationName = "   ", operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val response = client.get("/api/v1/capabilities")
            val body = json.decodeFromString<CapabilitiesResponse>(response.bodyAsText())
            body.organizationName shouldBe null
        }
    }

    test("GET /api/v1/credits lists the components this server actually distributes") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
            val response = client.get("/api/v1/credits")
            response.status shouldBe HttpStatusCode.OK
            val body = json.decodeFromString<CreditsResponse>(response.bodyAsText())

            body.components.shouldNotBeEmpty()
            body.components.forEach { it.surfaces shouldContain "server" }
            body.components.map { it.name } shouldContain "EU DSS (Digital Signature Services)"
            body.components.map { it.name } shouldNotContain "Clikt"
        }
    }

    /** What `GET /api/v1/credits` answers on a server released as [version], or as none where it is `null`. */
    suspend fun creditsOfServerReleasedAs(version: String?): CreditsResponse {
        val config = ServerConfig(
            listen = ListenConfig(host = "127.0.0.1"),
            operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
            cors = CorsConfig(allowedOrigins = listOf("*")),
        )
        var credits: CreditsResponse? = null
        mockkStatic("cz.pizavo.omnisign.ServerReleaseVersionKt")
        try {
            every { serverReleaseVersion(any()) } returns version
            testApplication {
                application { module(config) }
                credits = json.decodeFromString<CreditsResponse>(client.get("/api/v1/credits").bodyAsText())
            }
        } finally {
            unmockkStatic("cz.pizavo.omnisign.ServerReleaseVersionKt")
        }
        return credits.shouldNotBeNull()
    }

    test("GET /api/v1/credits carries OmniSign's own licence, source and attribution") {
        val body = creditsOfServerReleasedAs(null)

        body.license shouldBe "AGPL-3.0-or-later"
        body.source shouldBe "https://github.com/pizavo/omnisign"
        body.notices shouldBe "https://github.com/pizavo/omnisign/blob/main/THIRD-PARTY.md"
        body.poweredBy shouldBe "OmniSign"
    }

    test("GET /api/v1/credits of a released server links to the source and the notices under its own tag") {
        val body = creditsOfServerReleasedAs("2.2.0")

        body.source shouldBe "https://github.com/pizavo/omnisign/tree/server/v2.2.0"
        body.notices shouldBe "https://github.com/pizavo/omnisign/blob/server/v2.2.0/THIRD-PARTY.md"
    }

    val directTls = ServerConfig(
        listen = ListenConfig(host = "127.0.0.1"),
        tls = TlsConfig(keystorePath = "unused.p12", hsts = HstsConfig()),
        operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
        cors = CorsConfig(allowedOrigins = listOf("https://app.example.org")),
    )
    val noAuthSecrets = authSecrets.copy(jwtSecret = null)

    test("with direct TLS, plain HTTP answers the health check and redirects anything else to HTTPS") {
        testApplication {
            application { module(directTls, noAuthSecrets) }
            val client = createClient { followRedirects = false }

            client.get("http://localhost$HEALTH_PATH").status shouldBe HttpStatusCode.OK
            val redirect = client.get("http://localhost/api/v1/capabilities?probe=1")
            redirect.status shouldBe HttpStatusCode.MovedPermanently
            redirect.headers[HttpHeaders.Location] shouldBe "https://localhost:18443/api/v1/capabilities?probe=1"
            client.get("https://localhost/api/v1/capabilities").status shouldBe HttpStatusCode.OK
        }
    }

    test("with direct TLS, Strict-Transport-Security goes only on responses sent over TLS") {
        testApplication {
            application { module(directTls, noAuthSecrets) }
            val client = createClient { followRedirects = false }

            client.get("http://localhost$HEALTH_PATH").headers[HttpHeaders.StrictTransportSecurity].shouldBeNull()
            client.get("http://localhost/api/v1/capabilities").headers[HttpHeaders.StrictTransportSecurity]
                .shouldBeNull()
            client.get("https://localhost$HEALTH_PATH").headers[HttpHeaders.StrictTransportSecurity] shouldBe
                "max-age=31536000; includeSubDomains"
        }
    }

    test("with direct TLS, a CORS preflight over plain HTTP is redirected, where over TLS it is answered") {
        testApplication {
            application { module(directTls, noAuthSecrets) }
            val client = createClient { followRedirects = false }
            val preflight: HttpRequestBuilder.() -> Unit = {
                header(HttpHeaders.Origin, "https://app.example.org")
                header(HttpHeaders.AccessControlRequestMethod, "POST")
            }

            val plain = client.options("http://localhost/api/v1/validate", preflight)
            plain.status shouldBe HttpStatusCode.MovedPermanently
            plain.headers[HttpHeaders.AccessControlAllowOrigin].shouldBeNull()
            val secure = client.options("https://localhost/api/v1/validate", preflight)
            secure.status shouldBe HttpStatusCode.OK
            secure.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe "https://app.example.org"
        }
    }

    test("behind a reverse proxy, plain HTTP is served, still with the tls block's Strict-Transport-Security") {
        testApplication {
            val proxied = directTls.copy(proxy = ProxyConfig(enabled = true, trusted = listOf("127.0.0.1")))
            application { module(proxied, noAuthSecrets) }
            val client = createClient { followRedirects = false }

            val response = client.get("http://localhost/api/v1/capabilities")
            response.status shouldBe HttpStatusCode.OK
            response.headers[HttpHeaders.StrictTransportSecurity] shouldBe "max-age=31536000; includeSubDomains"
        }
    }

    test("GET /api/v1/credits stays public when authentication is enabled") {
        testApplication {
            application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), auth = authConfig, operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*"))), authSecrets) }
            val response = client.get("/api/v1/credits")
            response.status shouldBe HttpStatusCode.OK
            json.decodeFromString<CreditsResponse>(response.bodyAsText()).components.shouldNotBeEmpty()
        }
    }
})

