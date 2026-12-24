package cz.pizavo.omnisign.ades.policy

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.FAIL
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.IGNORE
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.INFORM
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.WARN
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.validation.policy.CryptographicSuiteUtils
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * Verifies that [SigningKeyExpirationChecker] judges a signing key by the dates and levels validation
 * judges the signature by, at a time each case names itself.
 */
class SigningKeyExpirationCheckerTest : FunSpec({

	val unset = AlgorithmConstraintsConfig()

	/** Midnight UTC, at which [date] begins. */
	fun startOf(date: LocalDate): Instant = date.atStartOfDayIn(TimeZone.UTC)

	/** What a checker finds at [now] about a key of [size] bits that signs with [algorithm]. */
	fun judge(
		algorithm: EncryptionAlgorithm,
		size: Int,
		now: Instant,
		constraints: AlgorithmConstraintsConfig = unset,
	): ExpiredSigningKey? {
		val clock = mockk<Clock> { every { now() } returns now }
		return SigningKeyExpirationChecker(clock = clock).expiredKey(algorithm, size, constraints)
	}

	/** Constraints whose level is [level] for an algorithm that expired before the policy's update and after it. */
	fun atLevel(level: AlgorithmConstraintLevel, vararg overrides: Pair<String, String>) = AlgorithmConstraintsConfig(
		expirationLevel = level,
		expirationLevelAfterUpdate = level,
		expirationDateOverrides = mapOf(*overrides),
	)

	test("by default a 2048-bit RSA key is fine until 2027-01-01 and signs with a warning from its first moment") {
		val expiry = LocalDate(2027, 1, 1)

		listOf(EncryptionAlgorithm.RSA, EncryptionAlgorithm.RSASSA_PSS).forEach { algorithm ->
			withClue(algorithm) {
				judge(algorithm, 2048, startOf(expiry) - 1.milliseconds).shouldBeNull()
				judge(algorithm, 2048, startOf(expiry)) shouldBe ExpiredSigningKey(expiry, refused = false)
			}
		}
	}

	test("a key expires at the moment at which DSS stops accepting its signature") {
		val suite = AdESPolicy().cryptographicSuite(unset).shouldNotBeNull()
		val expiry = startOf(LocalDate(2027, 1, 1))

		listOf(expiry - 1.milliseconds, expiry, expiry + 1.milliseconds).forEach { moment ->
			withClue(moment) {
				val reliable = CryptographicSuiteUtils.isSignatureAlgorithmReliableAtTime(
					suite, SignatureAlgorithm.RSA_SHA512, "2048", Date(moment.toEpochMilliseconds()),
				)
				(judge(EncryptionAlgorithm.RSA, 2048, moment) == null) shouldBe reliable
			}
		}
	}

	test("a key is held to the dates of signatures, which a policy may set apart from those of timestamps") {
		val expiry = LocalDate(2027, 1, 1)
		val signatures = AdESPolicy().cryptographicSuite(unset, context = Context.SIGNATURE).shouldNotBeNull()
		val policy = mockk<AdESPolicy> { every { cryptographicSuite(unset, null, Context.SIGNATURE) } returns signatures }
		val clock = mockk<Clock> { every { now() } returns startOf(expiry) }

		SigningKeyExpirationChecker(policy, clock).expiredKey(EncryptionAlgorithm.RSA, 2048, unset) shouldBe
			ExpiredSigningKey(expiry, refused = false)
	}

	test("a key whose date is before the policy's update is refused by default, and one of another size has its own") {
		val now = startOf(LocalDate(2026, 6, 1))

		judge(EncryptionAlgorithm.RSA, 1024, now) shouldBe ExpiredSigningKey(LocalDate(2019, 10, 1), refused = true)
		judge(EncryptionAlgorithm.ECDSA, 224, now) shouldBe ExpiredSigningKey(LocalDate(2021, 10, 1), refused = true)
		judge(EncryptionAlgorithm.RSA, 3072, now).shouldBeNull()
		judge(EncryptionAlgorithm.ECDSA, 256, now).shouldBeNull()
	}

	test("a key smaller than every size the policy dates has the date of the smallest") {
		judge(EncryptionAlgorithm.RSA, 512, startOf(LocalDate(2026, 6, 1))) shouldBe
			ExpiredSigningKey(LocalDate(2010, 8, 1), refused = true)
	}

	test("a key whose size DSS cannot tell is not judged") {
		val now = startOf(LocalDate(2028, 1, 1))

		judge(EncryptionAlgorithm.RSA, 0, now).shouldBeNull()
		judge(EncryptionAlgorithm.RSA, -1, now).shouldBeNull()
		judge(EncryptionAlgorithm.RSA, 1, now).shouldNotBeNull()
	}

	test("each level means for a key what it means for validation, and the weaker two say nothing") {
		val now = startOf(LocalDate(2028, 1, 1))
		val expiry = LocalDate(2027, 1, 1)

		judge(EncryptionAlgorithm.RSA, 2048, now, atLevel(FAIL)) shouldBe ExpiredSigningKey(expiry, refused = true)
		judge(EncryptionAlgorithm.RSA, 2048, now, atLevel(WARN)) shouldBe ExpiredSigningKey(expiry, refused = false)
		judge(EncryptionAlgorithm.RSA, 2048, now, atLevel(INFORM)).shouldBeNull()
		judge(EncryptionAlgorithm.RSA, 2048, now, atLevel(IGNORE)).shouldBeNull()
	}

	test("the policy update date decides which of the two levels applies, and a date equal to it is no later one") {
		val now = startOf(LocalDate(2028, 1, 1))

		/** Whether a key is refused when the policy was updated on [date] and only a date up to that one is FAIL. */
		fun refusedWhenUpdated(date: String): Boolean? = judge(
			EncryptionAlgorithm.RSA, 2048, now,
			AlgorithmConstraintsConfig(
				expirationLevel = FAIL, expirationLevelAfterUpdate = WARN, policyUpdateDate = date,
			),
		)?.refused

		refusedWhenUpdated("2026-12-31") shouldBe false
		refusedWhenUpdated("2027-01-01") shouldBe true
		refusedWhenUpdated("2027-01-02") shouldBe true
	}

	test("the user's dates count, for one key size and for every size, and leave other keys alone") {
		val now = startOf(LocalDate(2028, 1, 1))

		judge(EncryptionAlgorithm.RSA, 2048, now, atLevel(FAIL, "RSA:1900" to "2030-12-31")).shouldBeNull()
		judge(EncryptionAlgorithm.RSA, 4096, now, atLevel(FAIL, "RSA" to "2027-06-30")) shouldBe
			ExpiredSigningKey(LocalDate(2027, 6, 30), refused = true)
		judge(EncryptionAlgorithm.ECDSA, 256, now, atLevel(FAIL, "RSA" to "2027-06-30")).shouldBeNull()
	}

	test("the date of a hash algorithm is not taken for the key's") {
		judge(
			EncryptionAlgorithm.RSA, 4096, startOf(LocalDate(2028, 1, 1)),
			atLevel(FAIL, "SHA256" to "2020-01-01", "SHA512" to "2021-01-01"),
		).shouldBeNull()
	}

	test("a key of a type the policy sets no date for never expires, an override for it included") {
		val now = startOf(LocalDate(2028, 1, 1))

		judge(EncryptionAlgorithm.EDDSA, 256, now, atLevel(FAIL)).shouldBeNull()
		judge(EncryptionAlgorithm.EDDSA, 256, now, atLevel(FAIL, "EDDSA" to "2027-01-01")).shouldBeNull()
	}
})
