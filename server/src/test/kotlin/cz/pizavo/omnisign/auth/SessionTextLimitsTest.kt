package cz.pizavo.omnisign.auth

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Verifies how the texts an identity provider sends about a user are held to what the tables of the sessions
 * database hold: a display name that is too long is shortened between two characters, an ID or an address that is too
 * long is named, and the tables hold every text up to the limits.
 */
class SessionTextLimitsTest : FunSpec({

	val waving = "\uD83D\uDC4B"
	val family = "\uD83D\uDC69\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
	val accented = "e\u0301"

	/** A user with the texts given, and short ones for the rest. */
	fun user(userId: String = "u1", email: String? = "u1@example.com", displayName: String? = "Alice") =
		AuthenticatedPrincipal(userId, email, displayName, "idp", Instant.fromEpochSeconds(1_800_000_000))

	test("a display name the tables hold stays as it is") {
		listOf("", "Alice Example", "a".repeat(256), waving.repeat(256)).forEach { name ->
			name.shortenedDisplayName() shouldBe name
		}
	}

	test("a longer display name keeps the characters that fit, none of them cut in half") {
		val names = mapOf(
			"a".repeat(257) to "a".repeat(256),
			waving.repeat(300) to waving.repeat(256),
			"a".repeat(255) + waving.repeat(2) to "a".repeat(255) + waving,
			"a".repeat(255) + accented to "a".repeat(255),
			"a".repeat(254) + family + "b" to "a".repeat(254),
			"a".repeat(251) + family + "b" to "a".repeat(251) + family,
		)
		names.forEach { (name, shortened) ->
			withClue("${name.takeLast(12)} of ${name.length}") { name.shortenedDisplayName() shouldBe shortened }
		}
	}

	test("a single character longer than the tables hold is cut to what they do") {
		("e" + "\u0301".repeat(400)).shortenedDisplayName() shouldBe "e" + "\u0301".repeat(255)
	}

	test("an ID or an address the tables do not hold is named") {
		user(userId = "u".repeat(256), email = "e".repeat(320)).tooLongToStore().shouldBeNull()
		user(userId = waving.repeat(256), email = null).tooLongToStore().shouldBeNull()

		user(userId = "u".repeat(257)).tooLongToStore() shouldBe "an ID of more than 256 characters"
		user(email = "e".repeat(321)).tooLongToStore() shouldBe "an e-mail address of more than 320 characters"
	}

	test("the tables hold every text up to its limit") {
		val longest = AuthenticatedPrincipal(
			userId = waving.repeat(MAX_USER_ID_LENGTH),
			email = "e".repeat(MAX_EMAIL_LENGTH),
			displayName = waving.repeat(MAX_DISPLAY_NAME_LENGTH),
			providerName = "p".repeat(MAX_PROVIDER_NAME_LENGTH),
			authTime = Instant.fromEpochSeconds(1_800_000_000),
		)
		val database = connectSessionsDb(tempdir().resolve("sessions.db"))
		val pkce = PkceService(ExposedPkceVerifierStore(database).also { it.initSchema() })
		val codes = ExposedHandoffCodeStore(database, pkce).also { it.initSchema() }
		val tokens = ExposedRefreshTokenStore(database).also { it.initSchema() }

		val code = codes.issue(longest, pkce.begin("state").challenge, 5.minutes)
		codes.consume(code, pkce.consume("state").shouldNotBeNull()) shouldBe longest

		val token = tokens.issue(longest, 5.minutes)
		tokens.rotate(token.token) { 5.minutes }.shouldNotBeNull().principal shouldBe longest
	}
})
