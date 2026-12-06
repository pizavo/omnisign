package cz.pizavo.omnisign.auth

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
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
 * Unit tests for [OidcUserInfoService]: the [toPrincipal][OidcUserInfoService.toPrincipal]
 * fallback chain for userId, email, and displayName, the reading of the `email_verified`
 * flag, and the GitHub email-list lookup.
 *
 * The shared [HttpClient] has a [MockEngine] that fails any request, since the mapping and
 * flag tests make none; the GitHub lookup tests build a client whose engine stands in for
 * GitHub's email list.
 */
class OidcUserInfoServiceTest : FunSpec({

    val service = OidcUserInfoService(HttpClient(MockEngine) { engine { addHandler { error("unused") } } })

    test("toPrincipal maps standard OIDC claims correctly") {
        val claims = buildJsonObject {
            put("sub", "user-abc-123")
            put("email", "user@example.com")
            put("name", "Alice Smith")
        }
        val principal = service.toPrincipal(claims, "google")

        principal.userId shouldBe "user-abc-123"
        principal.email shouldBe "user@example.com"
        principal.displayName shouldBe "Alice Smith"
        principal.providerName shouldBe "google"
    }

    test("toPrincipal falls back to 'id' when 'sub' is absent (GitHub numeric ID)") {
        val claims = buildJsonObject {
            put("id", "12345678")
            put("login", "octocat")
            put("email", "octocat@github.com")
            put("name", "The Octocat")
        }
        val principal = service.toPrincipal(claims, "github")

        principal.userId shouldBe "12345678"
    }

    test("toPrincipal falls back to 'login' when both 'sub' and 'id' are absent") {
        val claims = buildJsonObject {
            put("login", "octocat")
            put("email", "octocat@github.com")
        }
        val principal = service.toPrincipal(claims, "github")

        principal.userId shouldBe "octocat"
    }

    test("toPrincipal throws when no userId claim is present") {
        val claims = buildJsonObject {
            put("email", "user@example.com")
        }
        shouldThrow<IllegalStateException> {
            service.toPrincipal(claims, "unknown")
        }
    }

    test("toPrincipal returns null email when 'email' is absent (GitHub-private-email case)") {
        val claims = buildJsonObject {
            put("sub", "12345678")
            put("login", "octocat")
        }
        val principal = service.toPrincipal(claims, "github")

        principal.email shouldBe null
    }

    test("toPrincipal does NOT synthesise an email from 'login' when 'email' is absent") {
        val claims = buildJsonObject {
            put("sub", "user-abc")
            put("login", "synthetic-not-email")
        }
        val principal = service.toPrincipal(claims, "noemail")

        principal.email shouldBe null
    }

    test("toPrincipal falls back to 'preferred_username' for displayName when 'name' is absent") {
        val claims = buildJsonObject {
            put("sub", "u1")
            put("email", "u@example.com")
            put("preferred_username", "alice123")
        }
        val principal = service.toPrincipal(claims, "keycloak")

        principal.displayName shouldBe "alice123"
    }

    test("toPrincipal falls back to 'login' for displayName when 'name' and 'preferred_username' are absent") {
        val claims = buildJsonObject {
            put("sub", "u1")
            put("email", "u@example.com")
            put("login", "octocat")
        }
        val principal = service.toPrincipal(claims, "github")

        principal.displayName shouldBe "octocat"
    }

    test("toPrincipal sets displayName to null when no display name claim is present") {
        val claims = buildJsonObject {
            put("sub", "u1")
            put("email", "u@example.com")
        }
        val principal = service.toPrincipal(claims, "minimal")

        principal.displayName.shouldBeNull()
    }

    test("toPrincipal prefers 'sub' over 'id' and 'login' for userId") {
        val claims = buildJsonObject {
            put("sub", "primary-sub")
            put("id", "numeric-id")
            put("login", "username")
            put("email", "u@example.com")
        }
        val principal = service.toPrincipal(claims, "test")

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
        val principal = service.toPrincipal(claims, "test")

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
     * A service whose GitHub answers every request with [body] and [status], recording each
     * request in [requests].
     */
    fun githubService(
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

    test("fetchGitHubEmails asks GitHub's email list with the login's token") {
        val requests = mutableListOf<HttpRequestData>()

        githubService(octocatEmails, requests = requests).fetchGitHubEmails("gh-token")

        requests.single().url.toString() shouldBe OidcUserInfoService.GITHUB_USER_EMAILS_API_URL
        requests.single().headers[HttpHeaders.Authorization] shouldBe "Bearer gh-token"
    }

    test("fetchGitHubEmails reads each address with its flags, in the order GitHub lists them") {
        githubService(octocatEmails).fetchGitHubEmails("gh-token") shouldBe listOf(
            GitHubEmail("Octocat@Example.com", verified = true, primary = true),
            GitHubEmail("octo@unverified.example", verified = false, primary = false),
        )
    }

    test("fetchGitHubEmails reports no flag for an address the list says nothing about") {
        val unflagged = """[{"email": "dev@example.com", "primary": false, "visibility": null}]"""

        githubService(unflagged).fetchGitHubEmails("gh-token") shouldBe
            listOf(GitHubEmail("dev@example.com", verified = null, primary = false))
    }

    test("fetchGitHubEmails reads a flag holding anything but a recognisable yes as no") {
        val odd = """[{"email": "dev@example.com", "verified": 1, "primary": "yes", "visibility": null}]"""

        githubService(odd).fetchGitHubEmails("gh-token") shouldBe
            listOf(GitHubEmail("dev@example.com", verified = false, primary = false))
    }

    test("fetchGitHubEmails reports an address listed twice once, ignoring case, and lets a listing saying no win") {
        val twice = """
            [
              {"email": "Octocat@Example.com", "verified": true, "primary": false, "visibility": "public"},
              {"email": "octocat@example.com", "verified": false, "primary": true, "visibility": null}
            ]
        """.trimIndent()

        githubService(twice).fetchGitHubEmails("gh-token") shouldBe
            listOf(GitHubEmail("Octocat@Example.com", verified = false, primary = true))
    }

    test("fetchGitHubEmails keeps a lookalike apart from the address it imitates") {
        val lookalike = """
            [
              {"email": "ceo@fabrikam.com", "verified": false, "primary": true, "visibility": null},
              {"email": "ceo@fabrıkam.com", "verified": true, "primary": false, "visibility": null}
            ]
        """.trimIndent()

        githubService(lookalike).fetchGitHubEmails("gh-token") shouldBe listOf(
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

        githubService(partly).fetchGitHubEmails("gh-token") shouldBe
            listOf(GitHubEmail("dev@example.com", verified = true, primary = false))
    }

    test("fetchGitHubEmails reports no list when GitHub refuses it, as without the user:email scope") {
        githubService("""{"message": "Not Found"}""", HttpStatusCode.NotFound)
            .fetchGitHubEmails("gh-token")
            .shouldBeNull()
    }

    test("fetchGitHubEmails warns, naming the status and the user:email scope, when GitHub refuses the list") {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val auth = LoggerFactory.getLogger("cz.pizavo.omnisign.auth") as Logger
        auth.addAppender(appender)
        try {
            githubService("""{"message": "Not Found"}""", HttpStatusCode.NotFound).fetchGitHubEmails("gh-token")
        } finally {
            auth.detachAppender(appender)
        }

        val warning = appender.list.single { "email list" in it.formattedMessage }
        warning.level shouldBe Level.WARN
        warning.formattedMessage shouldContain "(HTTP 404)"
        warning.formattedMessage shouldContain "Request the user:email scope."
    }

    test("fetchGitHubEmails reports no list when the answer is no list") {
        githubService("""{"message": "unexpected"}""")
            .fetchGitHubEmails("gh-token")
            .shouldBeNull()
    }
})
