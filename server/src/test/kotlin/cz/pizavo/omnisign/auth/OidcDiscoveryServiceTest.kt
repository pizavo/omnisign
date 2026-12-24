package cz.pizavo.omnisign.auth

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.SsoProviderPreset
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Unit tests for [OidcDiscoveryService]'s TTL-based cache.
 *
 * The cache must (a) skip the network on a fresh hit, (b) refetch after the TTL
 * elapses, (c) serve the stale entry when a refetch fails after we already had one,
 * without another attempt for a minute, and (d) propagate the failure when the very
 * first fetch fails (no fallback available). One test per row of that table pins the
 * contract. A fetch of one provider's document must not hold up another provider's.
 */
class OidcDiscoveryServiceTest : FunSpec({

    val provider = OidcProviderConfig(
        name = "test-idp",
        clientId = "client-id",
        discoveryUrl = "https://idp.example/.well-known/openid-configuration",
        allowedEmailDomains = listOf("*"),
    )

    val discoveryJson = """
        {
          "issuer": "https://idp.example",
          "authorization_endpoint": "https://idp.example/authorize",
          "token_endpoint": "https://idp.example/token",
          "userinfo_endpoint": "https://idp.example/userinfo",
          "jwks_uri": "https://idp.example/jwks"
        }
    """.trimIndent()

    /** Run [block] and return the events the auth package logged meanwhile. */
    fun eventsLoggedBy(block: () -> Unit): List<ILoggingEvent> {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val auth = LoggerFactory.getLogger("cz.pizavo.omnisign.auth") as Logger
        auth.addAppender(appender)
        try {
            block()
        } finally {
            auth.detachAppender(appender)
        }
        return appender.list.toList()
    }

    /** Run [block] and return the warnings the auth package logged meanwhile. */
    fun warningsLoggedBy(block: () -> Unit): List<String> =
        eventsLoggedBy(block).filter { it.level == Level.WARN }.map { it.formattedMessage }

    /**
     * An HTTP client that answers each request with the status and body [responder] returns for the request's
     * number, counted from one, or with an error when there is no body, and a function that returns how many
     * requests it has answered.
     */
    fun mockClient(responder: (callIndex: Int) -> Pair<HttpStatusCode, String?>): Pair<HttpClient, () -> Int> {
        var callCount = 0
        val engine = MockEngine { _ ->
            callCount += 1
            val (status, body) = responder(callCount)
            if (body == null) {
                respondError(status)
            } else {
                respond(
                    content = ByteReadChannel(body),
                    status = status,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        }
        val client = HttpClient(engine) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }
        return client to { callCount }
    }

    test("first discover() call fetches the document from the IdP") {
        val (client, callCount) = mockClient { _ -> HttpStatusCode.OK to discoveryJson }
        val clock = FixedClock(Instant.fromEpochSeconds(1_700_000_000))
        val service = OidcDiscoveryService(client, clock)

        val doc = runBlocking { service.discover(provider) }
        doc.issuer shouldBe "https://idp.example"
        callCount() shouldBe 1
    }

    test("second call within the TTL window returns the cached document without refetching") {
        val (client, callCount) = mockClient { _ -> HttpStatusCode.OK to discoveryJson }
        val clock = FixedClock(Instant.fromEpochSeconds(1_700_000_000))
        val service = OidcDiscoveryService(client, clock)

        runBlocking { service.discover(provider) }
        clock.advance(23.hours)
        runBlocking { service.discover(provider) }

        callCount() shouldBe 1
    }

    test("call after the TTL elapses refetches the document") {
        val (client, callCount) = mockClient { _ -> HttpStatusCode.OK to discoveryJson }
        val clock = FixedClock(Instant.fromEpochSeconds(1_700_000_000))
        val service = OidcDiscoveryService(client, clock)

        runBlocking { service.discover(provider) }
        clock.advance(25.hours)
        runBlocking { service.discover(provider) }

        callCount() shouldBe 2
    }

    test("refetch failure after the TTL serves the stale cached entry and does not throw") {
        val firstResponse = discoveryJson
        val (client, callCount) = mockClient { callIndex ->
            if (callIndex == 1) HttpStatusCode.OK to firstResponse
            else HttpStatusCode.InternalServerError to null
        }
        val clock = FixedClock(Instant.fromEpochSeconds(1_700_000_000))
        val service = OidcDiscoveryService(client, clock)

        val first = runBlocking { service.discover(provider) }
        clock.advance(25.hours)
        val second = runBlocking { service.discover(provider) }

        callCount() shouldBe 2
        second shouldBe first
    }

    test("after a refresh fails, the stale document is served without another attempt for a minute") {
        val (client, callCount) = mockClient { callIndex ->
            if (callIndex == 1) HttpStatusCode.OK to discoveryJson
            else HttpStatusCode.InternalServerError to null
        }
        val clock = FixedClock(Instant.fromEpochSeconds(1_700_000_000))
        val service = OidcDiscoveryService(client, clock)

        val first = runBlocking { service.discover(provider) }
        clock.advance(25.hours)
        val warnings = warningsLoggedBy { runBlocking { service.discover(provider) } }
        clock.advance(59.seconds)
        val duringPause = runBlocking { service.discover(provider) }

        warnings shouldHaveSize 1
        warnings.single() shouldContain "Failed to refresh OIDC discovery document for 'test-idp'"
        warnings.single() shouldContain "will retry in 1m"
        callCount() shouldBe 2
        duringPause shouldBe first

        clock.advance(1.seconds)
        runBlocking { service.discover(provider) }

        callCount() shouldBe 3
    }

    test("a refresh that succeeds after a failed one keeps the document for the whole TTL again") {
        val (client, callCount) = mockClient { callIndex ->
            if (callIndex == 2) HttpStatusCode.InternalServerError to null
            else HttpStatusCode.OK to discoveryJson
        }
        val clock = FixedClock(Instant.fromEpochSeconds(1_700_000_000))
        val service = OidcDiscoveryService(client, clock)

        runBlocking { service.discover(provider) }
        clock.advance(25.hours)
        runBlocking { service.discover(provider) }
        clock.advance(2.minutes)
        runBlocking { service.discover(provider) }
        clock.advance(23.hours)
        runBlocking { service.discover(provider) }

        callCount() shouldBe 3
    }

    test("a fetch of one provider's document does not hold up the fetch of another's") {
        val other = provider.copy(
            name = "other-idp",
            discoveryUrl = "https://other.example/.well-known/openid-configuration",
        )
        val hungFetchStarted = CompletableDeferred<Unit>()
        val releaseHungFetch = CompletableDeferred<Unit>()
        val engine = MockEngine { request ->
            if (request.url.host == "idp.example") {
                hungFetchStarted.complete(Unit)
                releaseHungFetch.await()
            }
            respond(
                content = ByteReadChannel(discoveryJson),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = HttpClient(engine) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }
        val service = OidcDiscoveryService(client, FixedClock(Instant.fromEpochSeconds(1_700_000_000)))

        runBlocking {
            val hung = launch { service.discover(provider) }
            hungFetchStarted.await()

            val document = withTimeoutOrNull(5.seconds) { service.discover(other) }

            releaseHungFetch.complete(Unit)
            hung.join()
            document?.issuer shouldBe "https://idp.example"
        }
    }

    test("a refresh that is cancelled is no failure, so the next call refreshes the document") {
        var callCount = 0
        val refreshStarted = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val engine = MockEngine { _ ->
            callCount += 1
            if (callCount == 2) {
                refreshStarted.complete(Unit)
                releaseRefresh.await()
            }
            respond(
                content = ByteReadChannel(discoveryJson),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = HttpClient(engine) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }
        val clock = FixedClock(Instant.fromEpochSeconds(1_700_000_000))
        val service = OidcDiscoveryService(client, clock)

        val warnings = warningsLoggedBy {
            runBlocking {
                withTimeout(30.seconds) {
                    service.discover(provider)
                    clock.advance(25.hours)
                    val refresh = launch { service.discover(provider) }
                    refreshStarted.await()
                    refresh.cancelAndJoin()
                    releaseRefresh.complete(Unit)

                    refresh.isCancelled shouldBe true
                    service.discover(provider)
                }
            }
        }

        callCount shouldBe 3
        warnings.shouldBeEmpty()
    }

    test("a GitHub provider, which has no discovery document, is refused without a request") {
        val (client, callCount) = mockClient { _ -> HttpStatusCode.OK to discoveryJson }
        val service = OidcDiscoveryService(client, FixedClock(Instant.fromEpochSeconds(1_700_000_000)))
        val github = provider.copy(name = "github", preset = SsoProviderPreset.GITHUB, discoveryUrl = null)

        val refusal = shouldThrow<IllegalStateException> {
            runBlocking { service.discover(github) }
        }

        refusal.message shouldContain "has no discovery document"
        callCount() shouldBe 0
    }

    test("an answer with any status but a success is no discovery document, even when its body is one") {
        val movedJson = discoveryJson.replace("https://idp.example/token", "https://elsewhere.example/token")
        val refused = listOf(
            HttpStatusCode.Found,
            HttpStatusCode.NotFound,
            HttpStatusCode.ServiceUnavailable,
        )
        refused.forEach { status ->
            withClue(status) {
                val clock = FixedClock(Instant.fromEpochSeconds(1_700_000_000))
                val (failingClient, _) = mockClient { _ -> status to movedJson }

                val failure = shouldThrow<IllegalStateException> {
                    runBlocking { OidcDiscoveryService(failingClient, clock).discover(provider) }
                }
                failure.message shouldBe "The discovery endpoint answered with HTTP ${status.value}"

                val (client, callCount) = mockClient { callIndex ->
                    if (callIndex == 1) HttpStatusCode.OK to discoveryJson else status to movedJson
                }
                val service = OidcDiscoveryService(client, clock)
                val first = runBlocking { service.discover(provider) }
                clock.advance(25.hours)

                runBlocking { service.discover(provider) } shouldBe first
                callCount() shouldBe 2
            }
        }
    }

    test("first-fetch failure with no cached entry propagates the exception") {
        val (client, _) = mockClient { _ -> HttpStatusCode.InternalServerError to null }
        val clock = FixedClock(Instant.fromEpochSeconds(1_700_000_000))
        val service = OidcDiscoveryService(client, clock)

        shouldThrow<Exception> {
            runBlocking { service.discover(provider) }
        }
    }

    /**
     * A service whose IdP answers the requests [failing] counts, from one, with [failure], which gets the whole
     * URL of the request as the HTTP client's own exceptions do, and every other with the document.
     */
    fun serviceFailing(clock: FixedClock, failing: Set<Int>, failure: (String) -> Exception): OidcDiscoveryService {
        var callCount = 0
        val engine = MockEngine { request ->
            callCount += 1
            if (callCount in failing) throw failure(request.url.toString())
            respond(
                content = ByteReadChannel(discoveryJson),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        return OidcDiscoveryService(
            HttpClient(engine) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } },
            clock,
        )
    }

    val secrets = listOf("secret", "token", "user:", "#x")

    test("neither the log nor a failure shows the credentials in the document's URL") {
        val withCredentials = provider.copy(discoveryUrl = "https://user:secret@host/path?key=token#x")
        val timeout = { url: String -> IOException("Request timeout has expired [url=$url, request_timeout=10000 ms]") }
        val clock = FixedClock(Instant.fromEpochSeconds(1_700_000_000))
        val service = serviceFailing(clock, setOf(1, 3), timeout)

        val events = eventsLoggedBy {
            val failure = shouldThrow<OidcDiscoveryFetchException> {
                runBlocking { service.discover(withCredentials) }
            }
            failure.message shouldBe
                "The OIDC discovery document could not be fetched from https://...@host/path?...: IOException"
            secrets.forEach { failure.stackTraceToString() shouldNotContain it }

            runBlocking { service.discover(withCredentials) }
            clock.advance(25.hours)
            runBlocking { service.discover(withCredentials) }
        }

        events.map { it.formattedMessage }.take(2) shouldBe
            List(2) { "Fetching OIDC discovery document for 'test-idp' from https://...@host/path?..." }
        val refreshFailure = events.single { it.level == Level.WARN }.throwableProxy
        refreshFailure.message shouldContain "from https://...@host/path?...: IOException"
        refreshFailure.cause.shouldBeNull()
        events.forEach { event -> secrets.forEach { event.formattedMessage shouldNotContain it } }
    }

    test("a failure says why, unless its reason may name the host of a URL of which only the scheme is shown") {
        val refused = { _: String -> IOException("Connection refused: host") }
        val clock = FixedClock(Instant.fromEpochSeconds(1_700_000_000))

        /** The message of the failure to fetch the document at [url] when the connection is refused. */
        fun messageFor(url: String): String? = shouldThrow<OidcDiscoveryFetchException> {
            runBlocking { serviceFailing(clock, setOf(1), refused).discover(provider.copy(discoveryUrl = url)) }
        }.message

        messageFor("https://host/path?key=token") shouldBe "The OIDC discovery document could not be fetched from " +
            "https://host/path?...: IOException (Connection refused: host)"
        messageFor("https://host/secret==@idp.example/path") shouldBe
            "The OIDC discovery document could not be fetched from https://...: IOException"
    }

    test("a URL without credentials is logged whole, and its failure is the one the HTTP client raised") {
        val raised = IOException("Request timeout has expired [url=${provider.discoveryUrl}]")
        val service =
            serviceFailing(FixedClock(Instant.fromEpochSeconds(1_700_000_000)), setOf(1)) { raised }

        val events = eventsLoggedBy {
            shouldThrow<IOException> { runBlocking { service.discover(provider) } }.message shouldBe raised.message
        }

        events.single().formattedMessage shouldBe
            "Fetching OIDC discovery document for 'test-idp' from https://idp.example/.well-known/openid-configuration"
    }
})
