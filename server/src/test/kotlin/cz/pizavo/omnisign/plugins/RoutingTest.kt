package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.auth.AuthenticatedPrincipal
import cz.pizavo.omnisign.auth.JwtSessionService
import cz.pizavo.omnisign.auth.SESSIONS_DB_FILE_PROPERTY
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.JwtAlgorithmType
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.SessionConfig
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.module
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.request
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.plugin
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.routing.path
import io.ktor.server.testing.testApplication
import kotlin.time.Clock

/**
 * With authentication on, every route [configureRouting] mounts under `/api/v1`, other than the public health,
 * capabilities and credits routes, answers `401` to a request without a token and lets a request with a valid token
 * through. The routes are read from the server's routing tree rather than listed, so a route mounted outside the
 * `authenticate` block, today's or a later one, fails the first test; that the tree holds the protected routes known
 * today keeps the walk from passing over an empty tree.
 *
 * The server allows only `VALIDATE`, so a request with a valid token signs, timestamps and discovers nothing: those
 * routes answer `403`. The sessions database goes to a temporary file, in case a server with authentication on ever
 * opens it.
 */
class RoutingTest : FunSpec({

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
	val serverConfig = ServerConfig(
		listen = ListenConfig(host = "127.0.0.1"),
		auth = authConfig,
		operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
		cors = CorsConfig(allowedOrigins = listOf("*")),
	)
	val secrets = ServerSecrets(
		jwtSecret = jwtSecret,
		tlsKeystorePassword = null,
		tlsPrivateKeyPassword = null,
		signingKeystorePassword = null,
		oidcClientSecrets = emptyMap(),
	)
	val publicPaths = setOf("/api/v1/health", "/api/v1/capabilities", "/api/v1/credits")
	val knownProtectedRoutes = listOf(
		HttpMethod.Get to "/api/v1/config/global",
		HttpMethod.Get to "/api/v1/config/profiles",
		HttpMethod.Get to "/api/v1/config/profiles/x",
		HttpMethod.Get to "/api/v1/config/resolved",
		HttpMethod.Get to "/api/v1/config/trusted-certificates",
		HttpMethod.Get to "/api/v1/config/export",
		HttpMethod.Get to "/api/v1/certificates",
		HttpMethod.Post to "/api/v1/sign",
		HttpMethod.Post to "/api/v1/validate",
		HttpMethod.Post to "/api/v1/timestamp",
		HttpMethod.Post to "/api/v1/timestamp/inspect",
	)
	val sessionsDb = tempdir().resolve("sessions.db")

	beforeSpec { System.setProperty(SESSIONS_DB_FILE_PROPERTY, sessionsDb.absolutePath) }

	afterSpec { System.clearProperty(SESSIONS_DB_FILE_PROPERTY) }

	/**
	 * The method and path of each route the routing tree of [application] holds under `/api/v1`, other than
	 * [publicPaths], with every path parameter filled in as `x`.
	 */
	fun protectedRoutes(application: Application): List<Pair<HttpMethod, String>> =
		application.plugin(RoutingRoot).getAllRoutes().mapNotNull { route ->
			val method = (route.selector as? HttpMethodRouteSelector)?.method ?: return@mapNotNull null
			val path = route.path.replace(Regex("""\{[^}]*}"""), "x")
			(method to path).takeIf { path.startsWith("/api/v1/") && path !in publicPaths }
		}

	test("with auth.enabled true, every API route but health, capabilities and credits answers 401 without a token") {
		testApplication {
			lateinit var routes: List<Pair<HttpMethod, String>>
			application {
				module(serverConfig, secrets)
				routes = protectedRoutes(this)
			}
			startApplication()

			routes shouldContainAll knownProtectedRoutes
			for ((method, path) in routes) {
				withClue("$method $path") {
					client.request(path) { this.method = method }.status shouldBe HttpStatusCode.Unauthorized
				}
			}
		}
	}

	test("with auth.enabled true, every API route lets a request with a valid token through") {
		testApplication {
			lateinit var routes: List<Pair<HttpMethod, String>>
			application {
				module(serverConfig, secrets)
				routes = protectedRoutes(this)
			}
			startApplication()
			val token = JwtSessionService(authConfig.session, jwtSecret).issue(
				AuthenticatedPrincipal(
					userId = "u1",
					email = "user@example.com",
					displayName = null,
					providerName = "test",
					authTime = Clock.System.now(),
				),
			).shouldNotBeNull().token

			routes shouldContainAll knownProtectedRoutes
			for ((method, path) in routes) {
				withClue("$method $path") {
					client.request(path) {
						this.method = method
						bearerAuth(token)
					}.status shouldNotBe HttpStatusCode.Unauthorized
				}
			}
		}
	}
})
