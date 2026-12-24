package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.ades.policy.AdESPolicy
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import eu.europa.esig.dss.detailedreport.jaxb.XmlCC
import eu.europa.esig.dss.detailedreport.jaxb.XmlStatus
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.Level
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.i18n.I18nProvider
import eu.europa.esig.dss.i18n.MessageTag
import eu.europa.esig.dss.model.policy.CryptographicSuite
import eu.europa.esig.dss.model.policy.crypto.CryptographicSuiteEvaluation
import eu.europa.esig.dss.model.policy.crypto.CryptographicSuiteParameter
import eu.europa.esig.dss.validation.process.bbb.aov.cc.DigestAlgorithmCryptographicChecker
import eu.europa.esig.dss.validation.process.bbb.aov.cc.SignatureAlgorithmCryptographicChecker
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.util.Date
import java.util.Locale
import kotlin.time.Instant

/**
 * Verifies that [RenewalAlgorithmDates.fingerprint] is the same for every suite that holds algorithms to the same
 * dates and changes with any of them, whether an override or the policy itself moves it, and that a suite refuses an
 * algorithm, and holds it to a date, exactly where DSS's own checks of an algorithm do, but for a date DSS is told to
 * ignore, which counts too.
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

	/**
	 * A policy updated on [updated] that accepts [digest] and [signature], each as given, and sets [levels] for the
	 * digest algorithms, the signature algorithms, their key sizes, the dates, and the dates after the update.
	 */
	fun suiteAccepting(
		digest: Pair<DigestAlgorithm, Set<CryptographicSuiteEvaluation>>,
		signature: Pair<SignatureAlgorithm, Set<CryptographicSuiteEvaluation>>,
		levels: List<Level?> = List(5) { Level.FAIL },
		updated: Date? = null,
	): CryptographicSuite = mockk {
		every { acceptableDigestAlgorithms } returns mapOf(digest)
		every { acceptableSignatureAlgorithms } returns mapOf(signature)
		every { acceptableDigestAlgorithmsLevel } returns levels[0]
		every { acceptableSignatureAlgorithmsLevel } returns levels[1]
		every { acceptableSignatureAlgorithmsMiniKeySizeLevel } returns levels[2]
		every { algorithmsExpirationDateLevel } returns levels[3]
		every { algorithmsExpirationDateAfterUpdateLevel } returns levels[4]
		every { cryptographicSuiteUpdateDate } returns updated
	}

	val policyFile = tempfile("policy", ".xml")

	/** The suite of a policy file with [cryptographic] as its algorithm constraints. */
	fun suiteOf(cryptographic: String): CryptographicSuite {
		policyFile.writeText(
			"<ConstraintsParameters Name=\"Spec\" xmlns=\"http://dss.esig.europa.eu/validation/policy\">" +
				"<Description>A policy</Description>$cryptographic</ConstraintsParameters>",
		)
		return AdESPolicy().cryptographicSuite(policyFile = policyFile).shouldNotBeNull()
	}

	val i18n = I18nProvider(Locale.ENGLISH)
	val position = MessageTag.ACCM_POS_TST_SIG

	/** Whether one of these checks of DSS found fault with an algorithm, however severe the policy calls it. */
	fun XmlCC.refuses(): Boolean = constraint.any { it.status != XmlStatus.OK && it.status != XmlStatus.IGNORED }

	/** Whether DSS refuses [digest] on [date] under [suite]. */
	fun dssRefuses(suite: CryptographicSuite, digest: DigestAlgorithm, date: Instant): Boolean =
		DigestAlgorithmCryptographicChecker(i18n, digest, Date(date.toEpochMilliseconds()), position, suite)
			.execute().refuses()

	/** Whether DSS refuses [signature] with a key of [keySize] bits on [date] under [suite]. */
	fun dssRefuses(suite: CryptographicSuite, signature: SignatureAlgorithm, keySize: Int, date: Instant): Boolean =
		SignatureAlgorithmCryptographicChecker(
			i18n, signature, keySize.toString(), Date(date.toEpochMilliseconds()), position, suite,
		).execute().refuses()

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

	test("each question a policy asks or leaves out changes the fingerprint, but not how severe the answer is") {
		val digest = DigestAlgorithm.SHA256 to setOf(evaluation())
		val signature = SignatureAlgorithm.RSA_SHA256 to setOf(evaluation())

		/** The fingerprint of a policy updated on [updated] that sets [levels] for the same algorithms. */
		fun asking(levels: List<Level?>, updated: Date? = null): String = RenewalAlgorithmDates(
			listOf(suiteAccepting(digest, signature, levels, updated))
		).fingerprint.shouldNotBeNull()

		val all = List(5) { Level.FAIL }
		val none = List<Level?>(5) { null }
		val positions = all.indices
		val withoutOne = positions.map { left -> positions.map { if (it == left) null else Level.FAIL } }
		val onlyOne = positions.map { only -> positions.map { if (it == only) Level.FAIL else null } }
		(listOf(all, none) + withoutOne + onlyOne).map { asking(it) }.shouldBeUnique()
		asking(listOf(Level.WARN, Level.INFORM, Level.WARN, Level.INFORM, Level.IGNORE)) shouldBe asking(all)

		val ignoringOne = positions.map { ignored -> positions.map { if (it == ignored) Level.IGNORE else Level.FAIL } }
		(0..2).map { asking(ignoringOne[it]) } shouldBe (0..2).map { asking(withoutOne[it]) }
		listOf(asking(ignoringOne[3]), asking(all), asking(withoutOne[3])).shouldBeUnique()
		asking(ignoringOne[3], Date(1)) shouldBe asking(ignoringOne[3])

		for (levels in listOf(withoutOne[3], withoutOne[4], onlyOne[3], onlyOne[4])) {
			listOf(asking(levels), asking(levels, Date(1)), asking(levels, Date(2))).shouldBeUnique()
		}
		for (levels in listOf(all, none, withoutOne[0], onlyOne[0])) {
			asking(levels, Date(1)) shouldBe asking(levels)
		}
	}

	test("an algorithm is refused where DSS's checks refuse it, and expires on its date also where they ignore it") {
		val digests = listOf(DigestAlgorithm.SHA1, DigestAlgorithm.SHA256, DigestAlgorithm.SHA512)
		val signatures = listOf(
			SignatureAlgorithm.RSA_SHA1, SignatureAlgorithm.RSA_SHA256, SignatureAlgorithm.RSA_SHA512,
			SignatureAlgorithm.DSA_SHA256, SignatureAlgorithm.ECDSA_SHA256,
		)
		val dates = listOf("2010", "2014", "2018", "2026", "2040").map { Instant.parse("$it-06-01T00:00:00Z") }
		val suites = mutableMapOf<String, CryptographicSuite>()
		val differences = mutableListOf<String>()
		val answers = mutableSetOf<Boolean>()

		/** Every combination of constraints under [global], each left out or with one of [levels]. */
		fun policies(global: String, levels: List<String>): List<String> {
			/** The element called [name] with [algorithms], left out or with one of [attributes]. */
			fun variants(name: String, algorithms: String, attributes: List<String> = levels): List<String> =
				listOf("") + attributes.map { "<$name$it>$algorithms</$name>" }

			val afterUpdate = listOf("", " LevelAfterUpdate=\"FAIL\"", " LevelAfterUpdate=\"IGNORE\"")
			val parts = listOf(
				variants("AcceptableEncryptionAlgo", "<Algo>RSA</Algo><Algo>DSA</Algo>"),
				variants("MiniPublicKeySize", "<Algo Size=\"2048\">RSA</Algo>"),
				variants("AcceptableDigestAlgo", "<Algo>SHA1</Algo><Algo>SHA256</Algo>"),
				variants(
					"AlgoExpirationDate",
					"<Algo Date=\"2012-01-01\">SHA1</Algo><Algo>SHA256</Algo>" +
						"<Algo Date=\"2016-01-01\" Size=\"3000\">RSA</Algo>" +
						"<Algo Date=\"2030-01-01\" Size=\"4000\">RSA</Algo>",
					levels.flatMap { level -> afterUpdate.map { "$level$it UpdateDate=\"2020-01-01\"" } },
				),
			)
			return parts.fold(listOf("")) { joined, part -> joined.flatMap { before -> part.map { before + it } } }
				.map { "<Cryptographic$global>$it</Cryptographic>" }
		}

		/**
		 * Record where renewal, by [refuses] and [expiration], judges [what] under [policy] unlike DSS, whose checks
		 * [refusedBy] asks under a suite and on a date. A date DSS is told to ignore counts for renewal, so it is
		 * expected to count as it does once nothing is ignored; no algorithm has expired yet on the first of the dates.
		 */
		fun compare(
			what: String,
			policy: String,
			refuses: (CryptographicSuite) -> Boolean,
			expiration: (CryptographicSuite) -> Instant?,
			refusedBy: (CryptographicSuite, Instant) -> Boolean,
		) {
			val suite = suites.getOrPut(policy) { suiteOf(policy) }
			val strict = policy.replace("IGNORE", "FAIL").let { suites.getOrPut(it) { suiteOf(it) } }
			for (date in dates) {
				val expected = refusedBy(suite, date) || (refusedBy(strict, date) && !refusedBy(strict, dates.first()))
				val actual = refuses(suite) || expiration(suite)?.let { it <= date } == true
				answers += expected
				if (actual != expected) differences += "$what on $date under $policy: expected $expected, was $actual"
			}
		}

		val levels = Level.entries.map { " Level=\"$it\"" }
		val policies = policies("", listOf("", " Level=\"FAIL\"", " Level=\"IGNORE\"")) +
			levels.flatMap { policies(it, listOf("")) }
		for (policy in policies) {
			for (digest in digests) {
				compare(
					"$digest", policy, { it.refuses(digest) }, { it.expirationOf(digest) },
					{ suite, date -> dssRefuses(suite, digest, date) },
				)
			}
			for (signature in signatures) for (bits in listOf(1024, 2048, 3072, 4096)) {
				compare(
					"$signature with $bits bits", policy,
					{ it.refuses(signature, bits) }, { it.expirationOf(signature, bits) },
					{ suite, date -> dssRefuses(suite, signature, bits, date) },
				)
			}
		}

		policies.size shouldBe 768
		differences.take(5).shouldBeEmpty()
		answers shouldBe setOf(true, false)
	}

	test("a key whose size DSS does not know is refused only for its algorithm") {
		val algorithms = "<AcceptableEncryptionAlgo><Algo>RSA</Algo></AcceptableEncryptionAlgo>" +
			"<MiniPublicKeySize><Algo Size=\"2048\">RSA</Algo></MiniPublicKeySize>" +
			"<AcceptableDigestAlgo><Algo>SHA256</Algo></AcceptableDigestAlgo>"
		val strict = suiteOf("<Cryptographic Level=\"FAIL\">$algorithms</Cryptographic>")
		val silent = suiteOf("<Cryptographic>$algorithms</Cryptographic>")

		strict.refuses(SignatureAlgorithm.RSA_SHA256, null) shouldBe false
		strict.refuses(SignatureAlgorithm.RSA_SHA512, null) shouldBe true
		silent.refuses(SignatureAlgorithm.RSA_SHA512, null) shouldBe false
	}

	test("without one of the policies there is no fingerprint") {
		val suite = AdESPolicy().cryptographicSuite()

		RenewalAlgorithmDates(listOf(null)).fingerprint.shouldBeNull()
		RenewalAlgorithmDates(listOf(suite, null)).fingerprint.shouldBeNull()
		RenewalAlgorithmDates(listOf(null, suite)).fingerprint.shouldBeNull()
	}
})
