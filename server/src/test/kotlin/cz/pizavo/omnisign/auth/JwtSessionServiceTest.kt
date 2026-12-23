package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.config.JwtAlgorithmType
import cz.pizavo.omnisign.config.SessionConfig
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeEmpty
import kotlin.io.encoding.Base64

/**
 * Unit tests for [JwtSessionService] covering token issuance, round-trip verification,
 * tamper detection, the issuer and audience a token has to carry, expiry handling, and algorithm
 * selection.
 */
class JwtSessionServiceTest : FunSpec({

    val secret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive()

    val config = SessionConfig(
        algorithm = JwtAlgorithmType.HS512,
        issuer = "test-issuer",
        audience = "test-audience",
        tokenExpirySeconds = 3600,
    )
    val service = JwtSessionService(config, secret)

    val principal = AuthenticatedPrincipal(
        userId = "user-123",
        email = "test@example.com",
        displayName = "Test User",
        providerName = "google",
        authTime = kotlin.time.Clock.System.now(),
    )

    test("issue returns a non-empty token string") {
        val token = service.issue(principal)
        token.shouldNotBeEmpty()
    }

    test("verify round-trip restores all principal fields") {
        val token = service.issue(principal)
        val restored = service.verify(token)

        restored.shouldNotBeNull()
        restored.userId shouldBe principal.userId
        restored.email shouldBe principal.email
        restored.displayName shouldBe principal.displayName
        restored.providerName shouldBe principal.providerName
    }

    test("verify returns null for a tampered token") {
        val token = service.issue(principal)
        val tampered = token.dropLast(5) + "XXXXX"
        service.verify(tampered).shouldBeNull()
    }

    test("verify returns null for a token signed with a different secret") {
        val otherSecret = "different-jwt-secret-also-padded-to-64-bytes-for-hs512-rejection!!".sensitive()
        val otherService = JwtSessionService(config, otherSecret)
        val foreignToken = otherService.issue(principal)
        service.verify(foreignToken).shouldBeNull()
    }

    test("verify returns null for a token of another issuer signed with the same secret") {
        val otherService = JwtSessionService(config.copy(issuer = "other-issuer"), secret)
        service.verify(otherService.issue(principal)).shouldBeNull()
    }

    test("verify returns null for a token for another audience signed with the same secret") {
        val otherService = JwtSessionService(config.copy(audience = "other-audience"), secret)
        service.verify(otherService.issue(principal)).shouldBeNull()
    }

    test("verify returns null for a completely invalid string") {
        service.verify("not.a.jwt").shouldBeNull()
    }

    test("verify returns null for a token whose header or payload is no JSON object") {
        val (header, payload, signature) = service.issue(principal).split('.')

        listOf("null", "[]", "1", "\"text\"", "{}", "").forEach { json ->
            val part = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(json.encodeToByteArray())
            withClue(json) {
                service.verify("$part.$payload.$signature").shouldBeNull()
                service.verify("$header.$part.$signature").shouldBeNull()
            }
        }
    }

    test("verify returns null for an expired token") {
        val expiredService = JwtSessionService(config.copy(tokenExpirySeconds = -1), secret)
        val expiredToken = expiredService.issue(principal)
        expiredService.verify(expiredToken).shouldBeNull()
    }

    test("verify returns null for a forged token whose expiry lies beyond the representable time range") {
        val encoder = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
        val header = encoder.encode("""{"alg":"HS512","typ":"JWT"}""".encodeToByteArray())
        val payload = encoder.encode("""{"sub":"user-123","exp":99999999999999999}""".encodeToByteArray())
        val signature = encoder.encode("forged".encodeToByteArray())

        service.verify("$header.$payload.$signature").shouldBeNull()
    }

    test("principal with null displayName round-trips correctly") {
        val noPicPrincipal = principal.copy(displayName = null)
        val token = service.issue(noPicPrincipal)
        val restored = service.verify(token)

        restored.shouldNotBeNull()
        restored.displayName.shouldBeNull()
    }

    test("HS256 variant round-trips correctly") {
        val hs256Service = JwtSessionService(config.copy(algorithm = JwtAlgorithmType.HS256), secret)
        val token = hs256Service.issue(principal)
        hs256Service.verify(token)?.userId shouldBe principal.userId
    }

    test("HS384 variant round-trips correctly") {
        val hs384Service = JwtSessionService(config.copy(algorithm = JwtAlgorithmType.HS384), secret)
        val token = hs384Service.issue(principal)
        hs384Service.verify(token)?.userId shouldBe principal.userId
    }

    test("token from HS512 is not accepted by HS256 service") {
        val hs256Service = JwtSessionService(config.copy(algorithm = JwtAlgorithmType.HS256), secret)
        val hs512Token = service.issue(principal)
        hs256Service.verify(hs512Token).shouldBeNull()
    }

    test("asymmetric algorithm selection throws IllegalArgumentException") {
        shouldThrow<IllegalArgumentException> {
            JwtSessionService(config.copy(algorithm = JwtAlgorithmType.ES256), secret)
        }
    }
})
