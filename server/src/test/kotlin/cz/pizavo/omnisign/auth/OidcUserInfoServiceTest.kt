package cz.pizavo.omnisign.auth

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.SsoProviderPreset
import cz.pizavo.omnisign.data.repository.OutboundProxyException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * Unit tests for [OidcUserInfoService]: what [toPrincipal][OidcUserInfoService.toPrincipal]
 * takes for the userId, email, and displayName, the refusal of an error answer, the reading of
 * the `email_verified` flag, and the GitHub email-list lookup.
 *
 * The shared [HttpClient] has a [MockEngine] that fails any request, since the mapping and
 * flag tests make none; the tests that fetch something build a client whose engine stands in for
 * the provider.
 */
class OidcUserInfoServiceTest : FunSpec({

    val service = OidcUserInfoService(HttpClient(MockEngine) { engine { addHandler { error("unused") } } })

    /** A provider called [name] that goes by [preset]. */
    fun provider(name: String, preset: SsoProviderPreset? = null) =
        OidcProviderConfig(name = name, preset = preset, clientId = "client-id", allowedEmailDomains = listOf("*"))

    val google = provider("google", SsoProviderPreset.GOOGLE)
    val github = provider("github", SsoProviderPreset.GITHUB)

    test("toPrincipal maps standard OIDC claims correctly") {
        val claims = buildJsonObject {
            put("sub", "user-abc-123")
            put("email", "user@example.com")
            put("name", "Alice Smith")
        }
        val principal = service.toPrincipal(claims, google)

        principal.userId shouldBe "user-abc-123"
        principal.email shouldBe "user@example.com"
        principal.displayName shouldBe "Alice Smith"
        principal.providerName shouldBe "google"
    }

    test("toPrincipal shortens a display name the sessions database would not hold, whichever claim it is from") {
        val longName = "\uD83D\uDC4B".repeat(300)
        listOf("name", "preferred_username", "login").forEach { claim ->
            val claims = buildJsonObject {
                put("sub", "user-abc-123")
                put(claim, longName)
            }
            withClue(claim) { service.toPrincipal(claims, google).displayName shouldBe "\uD83D\uDC4B".repeat(256) }
        }
    }

    test("toPrincipal falls back to 'id' when 'sub' is absent (GitHub numeric ID)") {
        val claims = buildJsonObject {
            put("id", "12345678")
            put("login", "octocat")
            put("email", "octocat@github.com")
            put("name", "The Octocat")
        }
        val principal = service.toPrincipal(claims, github)

        principal.userId shouldBe "12345678"
    }

    test("toPrincipal falls back to 'login' when both 'sub' and 'id' are absent") {
        val claims = buildJsonObject {
            put("login", "octocat")
            put("email", "octocat@github.com")
        }
        val principal = service.toPrincipal(claims, github)

        principal.userId shouldBe "octocat"
    }

    test("toPrincipal throws when no userId claim is present") {
        val claims = buildJsonObject {
            put("email", "user@example.com")
        }
        listOf(google, github).forEach { provider ->
            withClue(provider.name) {
                shouldThrow<IllegalStateException> { service.toPrincipal(claims, provider) }
                    .message shouldContain "from provider '${provider.name}'"
            }
        }
    }

    test("toPrincipal takes 'id' and 'login' for the user of no provider but GitHub") {
        val claims = buildJsonObject {
            put("id", "12345678")
            put("login", "octocat")
        }
        val others = SsoProviderPreset.entries - SsoProviderPreset.GITHUB + null
        others.forEach { preset ->
            withClue(preset) {
                shouldThrow<IllegalStateException> { service.toPrincipal(claims, provider("other", preset)) }
            }
        }
    }

    test("toPrincipal takes an empty subject claim for none") {
        listOf("", "  ").forEach { empty ->
            withClue("'$empty'") {
                shouldThrow<IllegalStateException> {
                    service.toPrincipal(buildJsonObject { put("sub", empty) }, google)
                }
                val claims = buildJsonObject {
                    put("id", empty)
                    put("login", "octocat")
                }
                service.toPrincipal(claims, github).userId shouldBe "octocat"
            }
        }
    }

    test("toPrincipal returns null email when 'email' is absent (GitHub-private-email case)") {
        val claims = buildJsonObject {
            put("sub", "12345678")
            put("login", "octocat")
        }
        val principal = service.toPrincipal(claims, github)

        principal.email shouldBe null
    }

    test("toPrincipal does NOT synthesise an email from 'login' when 'email' is absent") {
        val claims = buildJsonObject {
            put("sub", "user-abc")
            put("login", "synthetic-not-email")
        }
        val principal = service.toPrincipal(claims, google)

        principal.email shouldBe null
    }

    test("toPrincipal falls back to 'preferred_username' for displayName when 'name' is absent") {
        val claims = buildJsonObject {
            put("sub", "u1")
            put("email", "u@example.com")
            put("preferred_username", "alice123")
        }
        val principal = service.toPrincipal(claims, google)

        principal.displayName shouldBe "alice123"
    }

    test("toPrincipal falls back to 'login' for displayName when 'name' and 'preferred_username' are absent") {
        val claims = buildJsonObject {
            put("sub", "u1")
            put("email", "u@example.com")
            put("login", "octocat")
        }
        val principal = service.toPrincipal(claims, github)

        principal.displayName shouldBe "octocat"
    }

    test("toPrincipal sets displayName to null when no display name claim is present") {
        val claims = buildJsonObject {
            put("sub", "u1")
            put("email", "u@example.com")
        }
        val principal = service.toPrincipal(claims, google)

        principal.displayName.shouldBeNull()
    }

    test("toPrincipal prefers 'sub' over 'id' and 'login' for userId") {
        val claims = buildJsonObject {
            put("sub", "primary-sub")
            put("id", "numeric-id")
            put("login", "username")
            put("email", "u@example.com")
        }
        val principal = service.toPrincipal(claims, google)

        principal.userId shouldBe "primary-sub"
    }

    test("toPrincipal prefers 'name' over 'preferred_username' and 'login' for displayName") {
        val claims = buildJsonObject {
            put("sub", "u1")
            put("email", "u@example.com")
            put("name", "Full Name")
            put("preferred_username", "user123")
            put("login", "loginname")
        }
        val principal = service.toPrincipal(claims, google)

        principal.displayName shouldBe "Full Name"
    }

    test("emailVerified reads a boolean email_verified claim") {
        service.emailVerified(buildJsonObject { put("email_verified", true) }) shouldBe true
        service.emailVerified(buildJsonObject { put("email_verified", false) }) shouldBe false
    }

    test("emailVerified reads the string form in any case, as Cognito's UserInfo sends it") {
        service.emailVerified(buildJsonObject { put("email_verified", "true") }) shouldBe true
        service.emailVerified(buildJsonObject { put("email_verified", "False") }) shouldBe false
    }

    test("emailVerified reports no flag when the claim is absent or JSON null") {
        service.emailVerified(buildJsonObject { put("email", "u@example.com") }).shouldBeNull()
        service.emailVerified(buildJsonObject { put("email_verified", JsonNull) }).shouldBeNull()
    }

    test("emailVerified reads a claim holding anything but a recognisable yes or no as no") {
        service.emailVerified(buildJsonObject { put("email_verified", 0) }) shouldBe false
        service.emailVerified(buildJsonObject { put("email_verified", 1) }) shouldBe false
        service.emailVerified(buildJsonObject { put("email_verified", "no") }) shouldBe false
        service.emailVerified(buildJsonObject { put("email_verified", buildJsonObject { }) }) shouldBe false
    }

    /**
     * A service whose GitHub, or other provider, answers every request with [body] and [status],
     * recording each request in [requests].
     */
    fun answering(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
        requests: MutableList<HttpRequestData> = mutableListOf(),
    ) = OidcUserInfoService(
        HttpClient(MockEngine { request ->
            requests += request
            respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        },
    )

    val octocatEmails = """
        [
          {"email": "Octocat@Example.com", "verified": true, "primary": true, "visibility": "public"},
          {"email": "octo@unverified.example", "verified": false, "primary": false, "visibility": null}
        ]
    """.trimIndent()

    test("fetchRawClaims returns the claims of a success, asked for with the login's token") {
        val requests = mutableListOf<HttpRequestData>()

        val claims = answering("""{"sub":"u1","schac_home_organization":"example.org"}""", requests = requests)
            .fetchRawClaims("https://idp.example/userinfo", "idp-token")

        claims shouldBe buildJsonObject {
            put("sub", "u1")
            put("schac_home_organization", "example.org")
        }
        requests.single().url.toString() shouldBe "https://idp.example/userinfo"
        requests.single().headers[HttpHeaders.Authorization] shouldBe "Bearer idp-token"
    }

    test("fetchRawClaims refuses any status but a success, naming it and nothing of the body") {
        val refused = listOf(
            HttpStatusCode.MultipleChoices,
            HttpStatusCode.BadRequest,
            HttpStatusCode.Unauthorized,
            HttpStatusCode.NotFound,
            HttpStatusCode.InternalServerError,
            HttpStatusCode.ServiceUnavailable,
        )
        refused.forEach { status ->
            withClue(status) {
                val failure = shouldThrow<IllegalStateException> {
                    answering("""{"sub":"request-4711","id":"request-4711"}""", status)
                        .fetchRawClaims("https://idp.example/userinfo", "idp-token")
                }

                failure.message shouldBe "The user-info endpoint answered with HTTP ${status.value}"
                failure.cause.shouldBeNull()
            }
        }
    }

    test("fetchGitHubEmails asks GitHub's email list with the login's token") {
        val requests = mutableListOf<HttpRequestData>()

        answering(octocatEmails, requests = requests).fetchGitHubEmails("gh-token")

        requests.single().url.toString() shouldBe OidcUserInfoService.GITHUB_USER_EMAILS_API_URL
        requests.single().headers[HttpHeaders.Authorization] shouldBe "Bearer gh-token"
    }

    test("fetchGitHubEmails reads all the addresses of an account that has more than GitHub sends unasked") {
        val addresses = (1..100).map { "address-$it@example.com" }
        val gitHub = HttpClient(MockEngine { request ->
            val asked = request.url.parameters["per_page"]?.toInt() ?: 30
            val page = addresses.take(asked.coerceAtMost(100)).map { """{"email":"$it","verified":true}""" }
            respond(
                page.joinToString(prefix = "[", postfix = "]"),
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }) {
            install(ContentNegotiation) { json() }
        }

        OidcUserInfoService(gitHub).fetchGitHubEmails("gh-token").shouldNotBeNull().map { it.email } shouldBe addresses
    }

    test("fetchGitHubEmails reads each address with its flags, in the order GitHub lists them") {
        answering(octocatEmails).fetchGitHubEmails("gh-token") shouldBe listOf(
            GitHubEmail("Octocat@Example.com", verified = true, primary = true),
            GitHubEmail("octo@unverified.example", verified = false, primary = false),
        )
    }

    test("fetchGitHubEmails reports no flag for an address the list says nothing about") {
        val unflagged = """[{"email": "dev@example.com", "primary": false, "visibility": null}]"""

        answering(unflagged).fetchGitHubEmails("gh-token") shouldBe
            listOf(GitHubEmail("dev@example.com", verified = null, primary = false))
    }

    test("fetchGitHubEmails reads a flag holding anything but a recognisable yes as no") {
        val odd = """[{"email": "dev@example.com", "verified": 1, "primary": "yes", "visibility": null}]"""

        answering(odd).fetchGitHubEmails("gh-token") shouldBe
            listOf(GitHubEmail("dev@example.com", verified = false, primary = false))
    }

    test("fetchGitHubEmails reports an address listed twice once, ignoring case, and lets a listing saying no win") {
        val twice = """
            [
              {"email": "Octocat@Example.com", "verified": true, "primary": false, "visibility": "public"},
              {"email": "octocat@example.com", "verified": false, "primary": true, "visibility": null}
            ]
        """.trimIndent()

        answering(twice).fetchGitHubEmails("gh-token") shouldBe
            listOf(GitHubEmail("Octocat@Example.com", verified = false, primary = true))
    }

    test("fetchGitHubEmails keeps a lookalike apart from the address it imitates") {
        val lookalike = """
            [
              {"email": "ceo@fabrikam.com", "verified": false, "primary": true, "visibility": null},
              {"email": "ceo@fabrıkam.com", "verified": true, "primary": false, "visibility": null}
            ]
        """.trimIndent()

        answering(lookalike).fetchGitHubEmails("gh-token") shouldBe listOf(
            GitHubEmail("ceo@fabrikam.com", verified = false, primary = true),
            GitHubEmail("ceo@fabrıkam.com", verified = true, primary = false),
        )
    }

    test("fetchGitHubEmails skips a listing without an address") {
        val partly = """
            [
              {"verified": true, "primary": true, "visibility": null},
              {"email": "dev@example.com", "verified": true, "primary": false, "visibility": null}
            ]
        """.trimIndent()

        answering(partly).fetchGitHubEmails("gh-token") shouldBe
            listOf(GitHubEmail("dev@example.com", verified = true, primary = false))
    }

    test("fetchGitHubEmails reports no list when GitHub refuses it, as without the user:email scope") {
        answering("""{"message": "Not Found"}""", HttpStatusCode.NotFound)
            .fetchGitHubEmails("gh-token")
            .shouldBeNull()
    }

    test("fetchGitHubEmails takes no list from an answer with any status but a success") {
        val list = """[{"email": "octocat@example.com", "primary": true, "verified": true}]"""
        answering(list).fetchGitHubEmails("gh-token").shouldNotBeNull()

        listOf(HttpStatusCode.Found, HttpStatusCode.NotFound, HttpStatusCode.BadGateway).forEach { status ->
            withClue(status) { answering(list, status).fetchGitHubEmails("gh-token").shouldBeNull() }
        }
    }

    test("fetchGitHubEmails warns, naming the status and the user:email scope, when GitHub refuses the list") {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val auth = LoggerFactory.getLogger("cz.pizavo.omnisign.auth") as Logger
        auth.addAppender(appender)
        try {
            answering("""{"message": "Not Found"}""", HttpStatusCode.NotFound).fetchGitHubEmails("gh-token")
        } finally {
            auth.detachAppender(appender)
        }

        val warning = appender.list.single { "email list" in it.formattedMessage }
        warning.level shouldBe Level.WARN
        warning.formattedMessage shouldContain "(HTTP 404)"
        warning.formattedMessage shouldContain "Request the user:email scope."
    }

    test("fetchRawClaims names the endpoint in the log without the access key in its URL") {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val auth = LoggerFactory.getLogger("cz.pizavo.omnisign.auth") as Logger
        val level = auth.level
        auth.addAppender(appender)
        try {
            auth.level = Level.DEBUG
            answering("""{"sub": "user"}""").fetchRawClaims("https://idp.example.com/userinfo?key=secret", "token")
        } finally {
            auth.level = level
            auth.detachAppender(appender)
        }

        appender.list.map { it.formattedMessage } shouldBe
            listOf("Fetching user info from https://idp.example.com/userinfo?...")
    }

    test("fetchGitHubEmails does not take a proxy that lets it down for an account without a list") {
        val service = OidcUserInfoService(HttpClient(MockEngine { throw OutboundProxyException("The proxy is down") }))

        shouldThrow<OutboundProxyException> { service.fetchGitHubEmails("gh-token") }
    }

    test("fetchGitHubEmails reports no list when the answer is no list") {
        answering("""{"message": "unexpected"}""")
            .fetchGitHubEmails("gh-token")
            .shouldBeNull()
    }
})
