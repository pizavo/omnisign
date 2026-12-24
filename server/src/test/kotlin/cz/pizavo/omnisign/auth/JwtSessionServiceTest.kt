package cz.pizavo.omnisign.auth

import com.auth0.jwt.JWT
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
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Unit tests for [JwtSessionService] covering token issuance, round-trip verification,
 * tamper detection, the issuer and audience a token has to carry, expiry handling, the end of the
 * session, which no token outlives, and algorithm selection.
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
        authTime = Clock.System.now(),
    )

    /** Issue a token for [user], whose session has to be under way, and return the JWT. */
    fun JwtSessionService.tokenFor(user: AuthenticatedPrincipal): String = issue(user).shouldNotBeNull().token

    test("issue returns a non-empty token string") {
        val token = service.tokenFor(principal)
        token.shouldNotBeEmpty()
    }

    test("verify round-trip restores all principal fields") {
        val token = service.tokenFor(principal)
        val restored = service.verify(token)

        restored.shouldNotBeNull()
        restored.userId shouldBe principal.userId
        restored.email shouldBe principal.email
        restored.displayName shouldBe principal.displayName
        restored.providerName shouldBe principal.providerName
    }

    test("verify returns null for a tampered token") {
        val token = service.tokenFor(principal)
        val tampered = token.dropLast(5) + "XXXXX"
        service.verify(tampered).shouldBeNull()
    }

    test("verify returns null for a token signed with a different secret") {
        val otherSecret = "different-jwt-secret-also-padded-to-64-bytes-for-hs512-rejection!!".sensitive()
        val otherService = JwtSessionService(config, otherSecret)
        val foreignToken = otherService.tokenFor(principal)
        service.verify(foreignToken).shouldBeNull()
    }

    test("verify returns null for a token of another issuer signed with the same secret") {
        val otherService = JwtSessionService(config.copy(issuer = "other-issuer"), secret)
        service.verify(otherService.tokenFor(principal)).shouldBeNull()
    }

    test("verify returns null for a token for another audience signed with the same secret") {
        val otherService = JwtSessionService(config.copy(audience = "other-audience"), secret)
        service.verify(otherService.tokenFor(principal)).shouldBeNull()
    }

    test("verify returns null for a completely invalid string") {
        service.verify("not.a.jwt").shouldBeNull()
    }

    test("verify returns null for a token whose header or payload is no JSON object") {
        val (header, payload, signature) = service.tokenFor(principal).split('.')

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
        val expiredToken = expiredService.tokenFor(principal)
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
        val token = service.tokenFor(noPicPrincipal)
        val restored = service.verify(token)

        restored.shouldNotBeNull()
        restored.displayName.shouldBeNull()
    }

    test("HS256 variant round-trips correctly") {
        val hs256Service = JwtSessionService(config.copy(algorithm = JwtAlgorithmType.HS256), secret)
        val token = hs256Service.tokenFor(principal)
        hs256Service.verify(token)?.userId shouldBe principal.userId
    }

    test("HS384 variant round-trips correctly") {
        val hs384Service = JwtSessionService(config.copy(algorithm = JwtAlgorithmType.HS384), secret)
        val token = hs384Service.tokenFor(principal)
        hs384Service.verify(token)?.userId shouldBe principal.userId
    }

    test("token from HS512 is not accepted by HS256 service") {
        val hs256Service = JwtSessionService(config.copy(algorithm = JwtAlgorithmType.HS256), secret)
        val hs512Token = service.tokenFor(principal)
        hs256Service.verify(hs512Token).shouldBeNull()
    }

    /** The start of the current second, by which the tests below set the clock of the service. */
    fun thisSecond(): Instant = Instant.fromEpochSeconds(Clock.System.now().epochSeconds)

    /** What the tests below configure: tokens of an hour in sessions of eight. */
    val eightHours = config.copy(maxSessionSeconds = 28_800)

    test("a token lasts its full time while the session has longer to go") {
        val now = thisSecond()
        val issued = JwtSessionService(eightHours, secret, FixedClock(now))
            .issue(principal.copy(authTime = now - 20_000.seconds)).shouldNotBeNull()

        issued.expiresIn shouldBe 3600
        JWT.decode(issued.token).expiresAt.time / 1000 shouldBe now.epochSeconds + 3600
    }

    test("a token issued shortly before the session ends expires with the session, and expiresIn says so") {
        val now = thisSecond()
        val authTime = now - 28_700.seconds
        val issued = JwtSessionService(eightHours, secret, FixedClock(now + 900.milliseconds))
            .issue(principal.copy(authTime = authTime)).shouldNotBeNull()

        val decoded = JWT.decode(issued.token)
        decoded.expiresAt.time / 1000 shouldBe eightHours.sessionEnd(authTime).epochSeconds
        issued.expiresIn shouldBe 101
        (decoded.expiresAt.time - decoded.issuedAt.time) / 1000 shouldBe issued.expiresIn
    }

    test("a session ends no earlier than the setting says, to the millisecond, and at most a second later") {
        val signedIn = thisSecond() - 28_740.seconds + 999.milliseconds
        val clock = FixedClock(Clock.System.now())
        val sessions = JwtSessionService(eightHours, secret, clock)
        val user = principal.copy(authTime = signedIn)
        val token = sessions.tokenFor(user)

        clock.advance(signedIn + 28_800.seconds - 1.milliseconds - clock.now())
        sessions.verify(token).shouldNotBeNull()
        sessions.issue(user).shouldNotBeNull().expiresIn shouldBe 1

        clock.advance(2.milliseconds)
        sessions.verify(token).shouldBeNull()
        sessions.issue(user).shouldBeNull()
    }

    test("a lowered maxSessionSeconds counts for the tokens issued before, whatever their own expiry says") {
        val lowered = JwtSessionService(eightHours.copy(maxSessionSeconds = 600), secret)

        lowered.verify(service.tokenFor(principal.copy(authTime = Clock.System.now() - 610.seconds))).shouldBeNull()
        lowered.verify(service.tokenFor(principal.copy(authTime = Clock.System.now() - 590.seconds))).shouldNotBeNull()
    }

    test("a maxSessionSeconds beyond the representable time range is no limit") {
        val unlimited = JwtSessionService(config.copy(maxSessionSeconds = Long.MAX_VALUE), secret)
        val issued = unlimited.issue(principal).shouldNotBeNull()

        issued.expiresIn shouldBe 3600
        unlimited.verify(issued.token).shouldNotBeNull()
    }

    test("asymmetric algorithm selection throws IllegalArgumentException") {
        shouldThrow<IllegalArgumentException> {
            JwtSessionService(config.copy(algorithm = JwtAlgorithmType.ES256), secret)
        }
    }
})
