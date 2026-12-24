package cz.pizavo.omnisign.auth

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.api.model.responses.TokenResponse
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.OutboundProxyConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.data.repository.OutboundHttpClient
import cz.pizavo.omnisign.data.repository.OutboundHttpRequest
import cz.pizavo.omnisign.data.repository.OutboundProxyException
import cz.pizavo.omnisign.data.repository.ProxyLoginGuard
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.module
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.Date
import javax.net.ssl.SSLHandshakeException
import kotlin.io.encoding.Base64

/**
 * Verifies that a sign-in reaches the identity provider through the `outboundProxy` of `server.yml` at each of its
 * steps, the discovery document, the code, the keys and the user, that the proxy learns nothing but the provider's
 * name, that nothing is sent to a server that does not prove to be the provider, and that a proxy that lets a step
 * down is the one the user and the log hear of, without any secret.
 *
 * The proxy and the provider behind it are a [FakeProviderProxy] on the loopback interface, and the server is built
 * as it is in production, with its own engine. The logins are kept in a temporary database.
 */
class OutboundProxyLoginTest : FunSpec({

	val app = "https://app.example.com/"
	val issuer = "https://${FakeProviderProxy.PROVIDER}"
	val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
	val secrets = ServerSecrets(
		jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive(),
		tlsKeystorePassword = null,
		tlsPrivateKeyPassword = null,
		signingKeystorePassword = null,
		oidcClientSecrets = mapOf("idp" to CLIENT_SECRET.sensitive()),
		outboundProxyPassword = PROXY_PASSWORD.sensitive(),
	)
	lateinit var sessionsDb: File

	beforeTest {
		sessionsDb = File.createTempFile("proxy-login-", ".db").also { it.delete() }
		System.setProperty(SESSIONS_DB_FILE_PROPERTY, sessionsDb.absolutePath)
	}

	afterTest {
		System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
		sessionsDb.delete()
		File("${sessionsDb.absolutePath}-journal").delete()
	}

	/** The unsigned bytes of [value] in unpadded Base64url, as a JWKS writes a key's numbers. */
	fun base64Url(value: BigInteger): String = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
		.encode(value.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())

	/** What the identity provider answers a request for [path] with, or `null` for a path it does not know. */
	fun provider(path: String): String? = when (path) {
		"/.well-known/openid-configuration" ->
			"""
			{"issuer":"$issuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$issuer/token",
			 "userinfo_endpoint":"$issuer/userinfo","jwks_uri":"$issuer/jwks"}
			""".trimIndent()

		"/token" -> {
			val idToken = JWT.create().withIssuer(issuer).withAudience("client-id").withSubject("u1").withKeyId("key-1")
				.withIssuedAt(Date()).withExpiresAt(Date(System.currentTimeMillis() + 60_000))
				.sign(Algorithm.RSA256(keys.public as RSAPublicKey, keys.private as RSAPrivateKey))
			"""{"access_token":"$ACCESS_TOKEN","token_type":"Bearer","id_token":"$idToken"}"""
		}

		"/jwks" -> (keys.public as RSAPublicKey).let {
			"""
			{"keys":[{"kid":"key-1","kty":"RSA","alg":"RS256","use":"sig",
			 "n":"${base64Url(it.modulus)}","e":"${base64Url(it.publicExponent)}"}]}
			""".trimIndent()
		}

		"/userinfo" -> """{"sub":"u1","email":"octocat@example.com"}"""
		else -> null
	}

	/**
	 * Run a server whose requests go through [proxy] with a login, or as the JVM's own settings say when it is `null`,
	 * and that returns its users to [app].
	 */
	fun serve(proxy: FakeProviderProxy?, block: suspend ApplicationTestBuilder.() -> Unit) = FakeProviderProxy.trusted {
		testApplication {
			application {
				module(
					ServerConfig(
						listen = ListenConfig(host = "127.0.0.1"),
						auth = AuthConfig(
							enabled = true,
							providers = listOf(
								OidcProviderConfig(
									name = "idp",
									clientId = "client-id",
									scopes = listOf("openid", "email"),
									discoveryUrl = "$issuer/.well-known/openid-configuration",
									allowedEmailDomains = listOf("*"),
								)
							),
							oauthStateSecret =
								"oauth-state-secret-padded-to-at-least-64-bytes-for-hmac-nonce-key!".sensitive(),
							allowedRedirectUris = listOf(app),
						),
						operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
						cors = CorsConfig(allowedOrigins = listOf("https://app.example.com")),
						outboundProxy = proxy?.let { OutboundProxyConfig(it.host, it.port, username = "alice") },
					),
					secrets,
				)
			}
			block()
		}
	}

	/** Sign in from [browser], to be returned to [app] when [returns], and give the callback's answer. */
	suspend fun signIn(browser: HttpClient, returns: Boolean): HttpResponse {
		val redirect = browser.get("/auth/redirect/idp") {
			if (returns) {
				url.parameters.append("returnTo", app)
				url.parameters.append("handoffChallenge", "challenge-value")
			}
		}
		val state = Url(redirect.headers[HttpHeaders.Location].shouldNotBeNull()).parameters["state"].shouldNotBeNull()
		return browser.get("/auth/callback/idp") {
			url.parameters.append("code", CODE)
			url.parameters.append("state", state)
		}
	}

	/** A client that follows no redirects and keeps the cookies the server sets, as a browser does. */
	fun ApplicationTestBuilder.browser() = createClient {
		followRedirects = false
		install(HttpCookies)
	}

	/** Run [block] and return every line logged meanwhile, at any level, with its exceptions. */
	fun logOf(block: () -> Unit): List<ILoggingEvent> {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
		root.addAppender(appender)
		try {
			block()
		} finally {
			root.detachAppender(appender)
		}
		return appender.list
	}

	/** All that [event] puts into the log, its stack traces included. */
	fun textOf(event: ILoggingEvent): String =
		"${event.formattedMessage} ${event.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty()}"

	test("a user signs in through the proxy, which logs the server in and learns the provider's name alone") {
		FakeProviderProxy(credentials = "alice:$PROXY_PASSWORD", provider = ::provider).use { proxy ->
			serve(proxy) {
				val answer = signIn(browser(), returns = false)

				answer.status shouldBe HttpStatusCode.OK
				Json.decodeFromString<TokenResponse>(answer.bodyAsText()).user.userId shouldBe "u1"
			}

			proxy.requests shouldContainExactly listOf(
				"GET /.well-known/openid-configuration HTTP/1.1",
				"POST /token HTTP/1.1",
				"GET /jwks HTTP/1.1",
				"GET /userinfo HTTP/1.1",
			)
			proxy.seen.map { it.lineSequence().first() }.toSet() shouldBe
				setOf("CONNECT ${FakeProviderProxy.PROVIDER}:443 HTTP/1.1")
			proxy.seen.forEach { request ->
				listOf(CODE, CLIENT_SECRET, ACCESS_TOKEN).forEach { request shouldNotContain it }
			}
		}
	}

	/** Check that [answer], to a user returned to [app] when [returned], blames the proxy without naming it. */
	suspend fun shouldBlameTheProxy(answer: HttpResponse, returned: Boolean) {
		if (returned) {
			answer.headers[HttpHeaders.Location] shouldBe "$app?error=PROXY_FAILED"
			return
		}
		answer.status shouldBe HttpStatusCode.Unauthorized
		Json.decodeFromString<ApiError>(answer.bodyAsText()) shouldBe ApiError(
			error = "PROXY_FAILED",
			message = "The server could not reach the identity provider, because the proxy it goes through did not " +
				"let its request pass. Start a new sign-in, and if that fails too, tell the operator of this server.",
		)
	}

	/** Check that [log] warns once about the login that failed at [proxy], and holds no secret in any line. */
	fun shouldWarnAboutTheProxy(log: List<ILoggingEvent>, proxy: FakeProviderProxy) {
		log.filter { it.level.isGreaterOrEqual(Level.WARN) && "idp" in it.formattedMessage }
			.map { it.formattedMessage } shouldContainExactly listOf(
			"Nobody was signed in through provider 'idp', because the server's request to it did not get through the " +
				"outbound proxy. The proxy ${proxy.host}:${proxy.port} did not open a connection to " +
				"${FakeProviderProxy.PROVIDER}:443, but answered with the HTTP status 403. Check the outboundProxy " +
				"block of server.yml or, without one, the Java system properties that name the proxy.",
		)
		log.map(::textOf).forEach { line ->
			listOf(CODE, CLIENT_SECRET, ACCESS_TOKEN, PROXY_PASSWORD, FakeProviderProxy.REFUSAL)
				.forEach { line shouldNotContain it }
		}
	}

	test("without an outboundProxy, a user signs in through the proxy the Java system properties name") {
		FakeProviderProxy(provider = ::provider).use { proxy ->
			val properties = mapOf("https.proxyHost" to proxy.host, "https.proxyPort" to "${proxy.port}")
			val before = properties.keys.associateWith(System::getProperty)
			properties.forEach(System::setProperty)
			try {
				serve(proxy = null) { signIn(browser(), returns = false).status shouldBe HttpStatusCode.OK }
			} finally {
				before.forEach { (name, value) ->
					if (value == null) System.clearProperty(name) else System.setProperty(name, value)
				}
			}

			proxy.requests.map { it.split(' ')[1] } shouldContainExactly
				listOf("/.well-known/openid-configuration", "/token", "/jwks", "/userinfo")
		}
	}

	test("nothing is sent through the proxy to a server that does not prove to be the one asked for") {
		FakeProviderProxy(provider = ::provider).use { proxy ->
			val client = OutboundHttpClient(HttpProxyConfig(proxy.host, proxy.port), ProxyLoginGuard())

			/** Ask [host] for its keys. */
			fun askForKeys(host: String) = client.newCall(
				OutboundHttpRequest(
					method = "GET",
					url = "https://$host/jwks",
					connectTimeoutMillis = 5_000,
					responseTimeoutMillis = 10_000,
				)
			).execute()

			shouldThrow<SSLHandshakeException> { askForKeys(FakeProviderProxy.PROVIDER) }
			FakeProviderProxy.trusted { shouldThrow<SSLHandshakeException> { askForKeys("another.test") } }
				.message.shouldNotBeNull() shouldContain "another.test"
			proxy.requests shouldBe emptyList()

			FakeProviderProxy.trusted { askForKeys(FakeProviderProxy.PROVIDER) }.status shouldBe 200
		}
	}

	test("a login that fails at the proxy blames the proxy, whichever request it refuses, and logs no secret") {
		mapOf("the code" to 1, "the keys" to 2, "the user" to 3).forEach { (request, tunnels) ->
			listOf(true, false).forEach { returns ->
				withClue("$request, returned to the app: $returns") {
					FakeProviderProxy(tunnels = tunnels, provider = ::provider).use { proxy ->
						val log = logOf {
							serve(proxy) { shouldBlameTheProxy(signIn(browser(), returns), returns) }
						}

						shouldWarnAboutTheProxy(log, proxy)
					}
				}
			}
		}
	}

	test("a server whose proxy refuses the discovery document does not start, and the error names the proxy") {
		FakeProviderProxy(credentials = "alice:another", provider = ::provider).use { proxy ->
			val failure = shouldThrow<OutboundProxyException> { serve(proxy) { startApplication() } }

			failure.message shouldBe "The proxy ${proxy.host}:${proxy.port} refused the username and password of " +
				"'alice'. They are not sent again until 15 minutes after the refusal, so that repeated attempts do " +
				"not lock the account"
			proxy.requests shouldBe emptyList()
		}
	}
}) {
	companion object {
		/** The code of the login, which the server redeems. */
		private const val CODE = "authorization-code-value"

		/** The server's secret at the provider. */
		private const val CLIENT_SECRET = "client-secret-value"

		/** The access token the provider gives for the code. */
		private const val ACCESS_TOKEN = "access-token-value"

		/** The password of the server's login at the proxy. */
		private const val PROXY_PASSWORD = "proxy-password-value"
	}
}
