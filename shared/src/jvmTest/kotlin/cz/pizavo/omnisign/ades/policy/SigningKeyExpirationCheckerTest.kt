package cz.pizavo.omnisign.ades.policy

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.FAIL
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.IGNORE
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.INFORM
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.WARN
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.validation.policy.CryptographicSuiteUtils
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * Verifies that [SigningKeyExpirationChecker] judges a signing key by the dates and levels validation
 * judges the signature by, at a time each case names itself, and that it warns of an algorithm that the
 * validation policy does not list.
 */
class SigningKeyExpirationCheckerTest : FunSpec({

	val unset = AlgorithmConstraintsConfig()
	val dates = DefaultPolicyDates()
	val rsaExpiry = dates.expiryOf2048Bits()
	val yearLater = rsaExpiry.plus(1, DateTimeUnit.YEAR)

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

	test("by default a 2048-bit RSA key is fine until the policy's date and signs with a warning from then on") {
		val expiries = mapOf(
			EncryptionAlgorithm.RSA to rsaExpiry,
			EncryptionAlgorithm.RSASSA_PSS to dates.expiryOf2048Bits("RSASSA-PSS"),
		)

		expiries.forEach { (algorithm, expiry) ->
			withClue(algorithm) {
				judge(algorithm, 2048, startOf(expiry) - 1.milliseconds).shouldBeNull()
				judge(algorithm, 2048, startOf(expiry)) shouldBe ExpiredSigningKey(expiry, refused = false)
			}
		}
	}

	test("a key expires at the moment at which DSS stops accepting its signature") {
		val suite = AdESPolicy().cryptographicSuite(unset).shouldNotBeNull()
		val expiry = startOf(rsaExpiry)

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
		val signatures = AdESPolicy().cryptographicSuite(unset, context = Context.SIGNATURE).shouldNotBeNull()
		val policy = mockk<AdESPolicy> { every { cryptographicSuite(unset, null, Context.SIGNATURE) } returns signatures }
		val clock = mockk<Clock> { every { now() } returns startOf(rsaExpiry) }

		SigningKeyExpirationChecker(policy, clock).expiredKey(EncryptionAlgorithm.RSA, 2048, unset) shouldBe
			ExpiredSigningKey(rsaExpiry, refused = false)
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
		val now = startOf(yearLater)

		judge(EncryptionAlgorithm.RSA, 2048, now, atLevel(FAIL)) shouldBe ExpiredSigningKey(rsaExpiry, refused = true)
		judge(EncryptionAlgorithm.RSA, 2048, now, atLevel(WARN)) shouldBe ExpiredSigningKey(rsaExpiry, refused = false)
		judge(EncryptionAlgorithm.RSA, 2048, now, atLevel(INFORM)).shouldBeNull()
		judge(EncryptionAlgorithm.RSA, 2048, now, atLevel(IGNORE)).shouldBeNull()
	}

	test("the policy update date decides which of the two levels applies, and a date equal to it is no later one") {
		/** Whether a key is refused when the policy was updated on [date] and only a date up to that one is FAIL. */
		fun refusedWhenUpdated(date: LocalDate): Boolean? = judge(
			EncryptionAlgorithm.RSA, 2048, startOf(yearLater),
			AlgorithmConstraintsConfig(
				expirationLevel = FAIL, expirationLevelAfterUpdate = WARN, policyUpdateDate = date.toString(),
			),
		)?.refused

		refusedWhenUpdated(rsaExpiry.minus(1, DateTimeUnit.DAY)) shouldBe false
		refusedWhenUpdated(rsaExpiry) shouldBe true
		refusedWhenUpdated(rsaExpiry.plus(1, DateTimeUnit.DAY)) shouldBe true
	}

	test("the user's dates count, for one key size and for every size, and leave other keys alone") {
		val now = startOf(yearLater)
		val passed = rsaExpiry.plus(6, DateTimeUnit.MONTH)
		val ahead = yearLater.plus(1, DateTimeUnit.DAY)

		judge(EncryptionAlgorithm.RSA, 2048, now, atLevel(FAIL, "RSA:1900" to "$ahead")).shouldBeNull()
		judge(EncryptionAlgorithm.RSA, 4096, now, atLevel(FAIL, "RSA" to "$passed")) shouldBe
			ExpiredSigningKey(passed, refused = true)
		judge(EncryptionAlgorithm.ECDSA, 256, now, atLevel(FAIL, "RSA" to "$passed")).shouldBeNull()
	}

	test("the user's date for one algorithm, ahead or passed, leaves the judgement of every other key as it is") {
		val now = startOf(yearLater)
		val warned = judge(EncryptionAlgorithm.RSA, 2048, now)
		warned.shouldNotBeNull().refused shouldBe false

		listOf(yearLater.minus(1, DateTimeUnit.DAY), yearLater.plus(1, DateTimeUnit.DAY)).forEach { date ->
			withClue(date) {
				val own = AlgorithmConstraintsConfig(
					expirationDateOverrides = mapOf("ECDSA:256" to "$date", "SHA256" to "$date"),
				)

				judge(EncryptionAlgorithm.RSA, 2048, now, own) shouldBe warned
				judge(EncryptionAlgorithm.RSA, 1024, now, own) shouldBe judge(EncryptionAlgorithm.RSA, 1024, now)
				judge(EncryptionAlgorithm.RSA, 3072, now, own).shouldBeNull()
			}
		}
	}

	test("the user's date for a key that has passed gives a warning, as the policy's own would") {
		val passed = AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("RSA:1900" to "2028-06-30"))
		val expiry = LocalDate(2028, 6, 30)

		judge(EncryptionAlgorithm.RSA, 2048, startOf(expiry) - 1.milliseconds, passed).shouldBeNull()
		judge(EncryptionAlgorithm.RSA, 2048, startOf(expiry), passed) shouldBe ExpiredSigningKey(expiry, refused = false)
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

	val eddsaNotListed = LocalizableText.of(MessageKey.SIGNING_KEY_TYPE_NOT_LISTED, "EdDSA")

	/** The configuration that validates under a copy of the default policy in which [change] has changed the text. */
	fun customPolicy(change: (String) -> String): ValidationConfig {
		val xml = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
		val changed = change(xml)
		changed shouldNotBe xml
		val file = tempfile(suffix = ".xml").apply { writeText(changed) }
		return ValidationConfig(policyType = ValidationPolicyType.CUSTOM_FILE, customPolicyPath = file.absolutePath)
	}

	/** This policy with EdDSA among the algorithms it accepts. */
	fun String.listingEdDsa(): String = replace("<Algo>PLAIN-ECDSA</Algo>", "<Algo>PLAIN-ECDSA</Algo><Algo>EdDSA</Algo>")

	/** This policy with [level] on the list of the algorithms it accepts. */
	fun String.listAtLevel(level: String): String =
		replace("<AcceptableEncryptionAlgo>", "<AcceptableEncryptionAlgo Level=\"$level\">")

	test("a key is warned about exactly when its algorithm signs nothing that the default policy accepts") {
		val suite = AdESPolicy().cryptographicSuite(context = Context.SIGNATURE).shouldNotBeNull()
		val pairs = mapOf(
			EncryptionAlgorithm.RSA to SignatureAlgorithm.RSA_SHA512,
			EncryptionAlgorithm.RSASSA_PSS to SignatureAlgorithm.RSA_SSA_PSS_SHA512_MGF1,
			EncryptionAlgorithm.DSA to SignatureAlgorithm.DSA_SHA512,
			EncryptionAlgorithm.ECDSA to SignatureAlgorithm.ECDSA_SHA512,
			EncryptionAlgorithm.PLAIN_ECDSA to SignatureAlgorithm.PLAIN_ECDSA_SHA512,
			EncryptionAlgorithm.EDDSA to SignatureAlgorithm.ED25519,
		)

		val warned = pairs.filterKeys { SigningKeyExpirationChecker().unlistedWarning(it, ValidationConfig()) != null }

		warned.values.toList() shouldBe
			pairs.values.filterNot { CryptographicSuiteUtils.isSignatureAlgorithmReliable(suite, it) }
		SigningKeyExpirationChecker().unlistedWarning(EncryptionAlgorithm.EDDSA, ValidationConfig()) shouldBe
			eddsaNotListed
	}

	test("a key is not warned about when the user's own policy file lists its algorithm") {
		val listing = customPolicy { it.listingEdDsa() }

		SigningKeyExpirationChecker().unlistedWarning(EncryptionAlgorithm.EDDSA, listing).shouldBeNull()
	}

	test("a policy file that is set but not chosen leaves the warning of the default policy") {
		val listing = customPolicy { it.listingEdDsa() }

		listOf(ValidationPolicyType.DEFAULT_ETSI, null).forEach { type ->
			val config = listing.copy(policyType = type)
			SigningKeyExpirationChecker().unlistedWarning(EncryptionAlgorithm.EDDSA, config) shouldBe eddsaNotListed
		}
	}

	test("a key is warned about at the levels at which validation speaks of its algorithm, and not at weaker ones") {
		val checker = SigningKeyExpirationChecker()

		listOf("FAIL", "WARN").forEach { level ->
			withClue(level) {
				checker.unlistedWarning(EncryptionAlgorithm.EDDSA, customPolicy { it.listAtLevel(level) }) shouldBe
					eddsaNotListed
			}
		}
		listOf("INFORM", "IGNORE").forEach { level ->
			withClue(level) {
				checker.unlistedWarning(EncryptionAlgorithm.EDDSA, customPolicy { it.listAtLevel(level) }).shouldBeNull()
			}
		}
	}

	test("a policy file that leaves out another algorithm has a key of that one warned about") {
		val withoutEcdsa = customPolicy { it.replace("<Algo>ECDSA</Algo>", "") }

		SigningKeyExpirationChecker().unlistedWarning(EncryptionAlgorithm.ECDSA, withoutEcdsa) shouldBe
			LocalizableText.of(MessageKey.SIGNING_KEY_TYPE_NOT_LISTED, "ECDSA")
		SigningKeyExpirationChecker().unlistedWarning(EncryptionAlgorithm.RSA, withoutEcdsa).shouldBeNull()
	}

	test("a policy file that cannot be used leaves the warning of the default policy") {
		val broken = tempfile(suffix = ".xml").apply { writeText("no policy") }
		val paths = listOf(broken.absolutePath, broken.absolutePath + ".missing", "", null, "\u0000")

		paths.forEach { path ->
			withClue(path) {
				val config = ValidationConfig(policyType = ValidationPolicyType.CUSTOM_FILE, customPolicyPath = path)
				SigningKeyExpirationChecker().unlistedWarning(EncryptionAlgorithm.EDDSA, config) shouldBe eddsaNotListed
				SigningKeyExpirationChecker().unlistedWarning(EncryptionAlgorithm.RSA, config).shouldBeNull()
			}
		}
	}
})
