package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.ades.policy.AdESPolicy
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.Level
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.model.policy.CryptographicSuite
import eu.europa.esig.dss.model.policy.crypto.CryptographicSuiteEvaluation
import eu.europa.esig.dss.model.policy.crypto.CryptographicSuiteParameter
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.util.Date

/**
 * Verifies that [RenewalAlgorithmDates.fingerprint] is the same for every suite that holds algorithms to the same
 * dates and changes with any of them, whether an override or the policy itself moves it.
 */
class RenewalAlgorithmDatesTest : FunSpec({

	/** The fingerprint of the bundled policy's suite under [config]. */
	fun fingerprintOf(config: AlgorithmConstraintsConfig): String =
		RenewalAlgorithmDates(listOf(AdESPolicy().cryptographicSuite(config))).fingerprint.shouldNotBeNull()

	/** The fingerprint of the bundled policy's suite with [overrides] as its dates. */
	fun withDates(vararg overrides: Pair<String, String>): String =
		fingerprintOf(AlgorithmConstraintsConfig(expirationDateOverrides = mapOf(*overrides)))

	/** What a policy says of an algorithm: keys from [min] to [max] bits are accepted from [start] to [end]. */
	fun evaluation(min: Int? = 3000, max: Int? = 8192, start: Long? = 1, end: Long? = 2) =
		CryptographicSuiteEvaluation().apply {
			parameterList = listOf(
				CryptographicSuiteParameter().also {
					it.name = "moduluslength"
					it.min = min
					it.max = max
				}
			)
			validityStart = start?.let(::Date)
			validityEnd = end?.let(::Date)
		}

	/** A policy that accepts [digest] and [signature], each as given, and sets the levels given for them. */
	fun suiteAccepting(
		digest: Pair<DigestAlgorithm, Set<CryptographicSuiteEvaluation>>,
		signature: Pair<SignatureAlgorithm, Set<CryptographicSuiteEvaluation>>,
		digestLevel: Level? = Level.FAIL,
		signatureLevel: Level? = Level.FAIL,
	): CryptographicSuite = mockk {
		every { acceptableDigestAlgorithms } returns mapOf(digest)
		every { acceptableSignatureAlgorithms } returns mapOf(signature)
		every { acceptableDigestAlgorithmsLevel } returns digestLevel
		every { acceptableSignatureAlgorithmsLevel } returns signatureLevel
	}

	/** The fingerprint of a policy that accepts [digest] and [signature], each as given. */
	fun accepting(
		digest: Pair<DigestAlgorithm, Set<CryptographicSuiteEvaluation>>,
		signature: Pair<SignatureAlgorithm, Set<CryptographicSuiteEvaluation>>,
	): String = RenewalAlgorithmDates(listOf(suiteAccepting(digest, signature))).fingerprint.shouldNotBeNull()

	test("a policy loaded again has the same fingerprint, whatever severity an expired algorithm has") {
		withDates() shouldBe withDates()
		fingerprintOf(
			AlgorithmConstraintsConfig(
				expirationLevel = AlgorithmConstraintLevel.WARN,
				expirationLevelAfterUpdate = AlgorithmConstraintLevel.INFORM,
				policyUpdateDate = "2020-01-01",
			),
		) shouldBe withDates()
	}

	test("overrides that come to the same dates have the same fingerprint, in any order and spelling") {
		withDates("SHA3_256" to "2030-01-01", "RSA:1900" to "2031-01-01") shouldBe
			withDates("RSA:1900" to "2031-01-01", "SHA3-256" to "2030-01-01")
	}

	test("each date of an override changes the fingerprint") {
		listOf(
			withDates(),
			withDates("SHA256" to "2030-01-01"),
			withDates("SHA256" to "2030-01-02"),
			withDates("SHA512" to "2030-01-01"),
			withDates("RSA:1900" to "2030-01-01"),
			withDates("RSA:3000" to "2030-01-01"),
			withDates("RSA" to "2020-01-01"),
		).shouldBeUnique()
	}

	test("each date and key size the policy itself gives an algorithm changes the fingerprint") {
		val sha256 = DigestAlgorithm.SHA256 to setOf(evaluation())
		val rsa = SignatureAlgorithm.RSA_SHA256 to setOf(evaluation())

		listOf(
			accepting(sha256, rsa),
			accepting(DigestAlgorithm.SHA512 to setOf(evaluation()), rsa),
			accepting(DigestAlgorithm.SHA256 to setOf(evaluation(end = null)), rsa),
			accepting(DigestAlgorithm.SHA256 to setOf(evaluation(), evaluation(end = 3)), rsa),
			accepting(sha256, SignatureAlgorithm.RSA_SHA512 to setOf(evaluation())),
			accepting(sha256, SignatureAlgorithm.RSA_SHA256 to setOf(evaluation(min = 3001))),
			accepting(sha256, SignatureAlgorithm.RSA_SHA256 to setOf(evaluation(max = null))),
			accepting(sha256, SignatureAlgorithm.RSA_SHA256 to setOf(evaluation(start = 0))),
			accepting(sha256, SignatureAlgorithm.RSA_SHA256 to setOf(evaluation(end = 3))),
			accepting(sha256, SignatureAlgorithm.RSA_SHA256 to setOf(CryptographicSuiteEvaluation())),
		).shouldBeUnique()
	}

	test("the order in which a policy lists the entries of an algorithm makes no difference") {
		val early = evaluation(min = 1900, end = 2)
		val late = evaluation(min = 3000, end = 3)
		val digest = DigestAlgorithm.SHA256 to setOf(evaluation())

		accepting(digest, SignatureAlgorithm.RSA_SHA256 to linkedSetOf(early, late)) shouldBe
			accepting(digest, SignatureAlgorithm.RSA_SHA256 to linkedSetOf(late, early))
	}

	test("each of two policies changes the fingerprint, and so does one that joins the other") {
		val digest = DigestAlgorithm.SHA256 to setOf(evaluation())
		val early = suiteAccepting(digest, SignatureAlgorithm.RSA_SHA256 to setOf(evaluation(end = 2)))
		val late = suiteAccepting(digest, SignatureAlgorithm.RSA_SHA256 to setOf(evaluation(end = 3)))

		listOf(listOf(early), listOf(late), listOf(early, early), listOf(early, late), listOf(late, late))
			.map { RenewalAlgorithmDates(it).fingerprint.shouldNotBeNull() }
			.shouldBeUnique()
	}

	test("whether a policy limits the algorithms at all changes the fingerprint, but not how severely") {
		val digest = DigestAlgorithm.SHA256 to setOf(evaluation())
		val signature = SignatureAlgorithm.RSA_SHA256 to setOf(evaluation())

		/** The fingerprint of a policy that sets [digestLevel] and [signatureLevel] for the same algorithms. */
		fun limitedAt(digestLevel: Level?, signatureLevel: Level?): String = RenewalAlgorithmDates(
			listOf(suiteAccepting(digest, signature, digestLevel, signatureLevel))
		).fingerprint.shouldNotBeNull()

		listOf(
			limitedAt(Level.FAIL, Level.FAIL),
			limitedAt(null, Level.FAIL),
			limitedAt(Level.FAIL, null),
			limitedAt(null, null),
		).shouldBeUnique()
		limitedAt(Level.WARN, Level.IGNORE) shouldBe limitedAt(Level.FAIL, Level.FAIL)
	}

	test("without one of the policies there is no fingerprint") {
		val suite = AdESPolicy().cryptographicSuite()

		RenewalAlgorithmDates(listOf(null)).fingerprint.shouldBeNull()
		RenewalAlgorithmDates(listOf(suite, null)).fingerprint.shouldBeNull()
		RenewalAlgorithmDates(listOf(null, suite)).fingerprint.shouldBeNull()
	}
})
