package cz.pizavo.omnisign.ades.policy

import ch.qos.logback.classic.Level as LogLevel
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.Level
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.enumerations.SubContext
import eu.europa.esig.dss.model.policy.CryptographicSuite
import eu.europa.esig.dss.policy.EtsiValidationPolicy
import eu.europa.esig.dss.validation.policy.CryptographicSuiteUtils
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.plus
import org.slf4j.LoggerFactory
import java.io.File
import java.util.*
import kotlin.time.Instant

/**
 * Verifies algorithm constraint application and disabled-algorithm enforcement
 * on the DSS validation policy, and that a policy file is read in place of the default,
 * which never stands in for a file that is missing or holds no validation policy. A date of the
 * constraints is written in the policy's own date format, and one that is not in the form
 * `YYYY-MM-DD` is passed over with a warning in the log, so DSS never reads it as no date at all.
 * A date is written only where that format reads it back as the same day, whatever the JVM's
 * default time zone. An override of a hash algorithm takes effect under its constant as under the
 * name DSS gives it. An expiry level the constraints leave unset keeps the policy's own, a custom
 * policy file's above all, and an override changes neither the policy's update date nor the date of
 * another algorithm. A disabled encryption algorithm leaves a policy file under every spelling DSS
 * reads it by, such as `EdDSA` and `EC`.
 */
class AdESPolicyTest : FunSpec({
	
	val policy = AdESPolicy()
	val dates = DefaultPolicyDates()
	val rsaExpiry = dates.expiryOf2048Bits().toString()
	
	fun signatureSuite(loaded: EtsiValidationPolicy) =
		loaded.getSignatureCryptographicConstraint(Context.SIGNATURE)

	/**
	 * The encryption algorithms [suite] still accepts. DSS no longer lists them directly: it
	 * pairs every acceptable encryption algorithm with every acceptable digest into signature
	 * algorithms, so an encryption algorithm is accepted exactly when some pair uses it.
	 */
	fun encryptionAlgorithms(suite: CryptographicSuite) =
		suite.acceptableSignatureAlgorithms.keys.mapTo(mutableSetOf()) { it.encryptionAlgorithm }

	/**
	 * The signature cryptographic suite DSS builds from the default policy with [overrides] applied.
	 */
	fun suiteWith(overrides: Map<String, String>): CryptographicSuite =
		policy.cryptographicSuite(AlgorithmConstraintsConfig(expirationDateOverrides = overrides)).shouldNotBeNull()
	
	/**
	 * The day, in UTC, a [keySize]-bit key of [algorithm] stops being acceptable in [suite], as DSS
	 * itself decides it from every key-size tier, or `null` when it never does.
	 */
	fun expiryIn(suite: CryptographicSuite, algorithm: SignatureAlgorithm, keySize: Int): String? =
		CryptographicSuiteUtils.getExpirationDate(suite, algorithm, keySize)
			?.let { Instant.fromEpochMilliseconds(it.time).toString().take(10) }
	
	/**
	 * The day, in UTC, a [keySize]-bit key of [algorithm] stops being acceptable under [overrides],
	 * as DSS itself decides it from every key-size tier, or `null` when it never does.
	 */
	fun expiry(algorithm: SignatureAlgorithm, keySize: Int, overrides: Map<String, String> = emptyMap()): String? =
		expiryIn(suiteWith(overrides), algorithm, keySize)
	
	/** The `Algo` entries of the default policy's expiry list once [overrides] are applied. */
	fun expiryEntries(overrides: Map<String, String>) =
		(policy.load(null, AlgorithmConstraintsConfig(expirationDateOverrides = overrides)) as EtsiValidationPolicy)
			.cryptographic?.algoExpirationDate?.algos.orEmpty()
	
	/**
	 * The day, in UTC, [algorithm] stops being acceptable under [overrides], as DSS decides it, or
	 * `null` when it never does.
	 */
	fun digestExpiry(algorithm: DigestAlgorithm, overrides: Map<String, String>): String? =
		CryptographicSuiteUtils.getExpirationDate(suiteWith(overrides), algorithm)
			?.let { Instant.fromEpochMilliseconds(it.time).toString().take(10) }
	
	test("load returns non-null policy with no file and no constraints") {
		policy.load(null, null).shouldNotBeNull()
	}

	test("load reads the policy a file holds instead of the default") {
		val xml = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
		val renamed = xml.replaceFirst("Name=\"QES AES/QC AES TL based\"", "Name=\"OmniSign test policy\"")
		renamed shouldNotBe xml
		val file = tempfile(suffix = ".xml").apply { writeText(renamed) }

		policy.load(null).policyName shouldBe "QES AES/QC AES TL based"
		policy.load(file).policyName shouldBe "OmniSign test policy"
	}

	test("load throws for a policy file that does not exist instead of loading the default") {
		shouldThrowAny { policy.load(File(tempdir(), "missing.xml")) }
	}

	test("load throws for a policy file that is empty or holds no validation policy") {
		shouldThrowAny { policy.load(tempfile(suffix = ".xml")) }
		shouldThrowAny { policy.load(tempfile(suffix = ".xml").apply { writeText("<NotAPolicy/>") }) }
	}

	test("load leaves no policy file open, so it can be deleted at once, even one it refuses") {
		val dir = tempdir()
		val xml = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
		val valid = File(dir, "policy.xml").apply { writeText(xml) }
		val refused = File(dir, "refused.xml").apply { writeText("<NotAPolicy/>") }

		policy.load(valid)
		shouldThrowAny { policy.load(refused) }

		valid.delete() shouldBe true
		refused.delete() shouldBe true
	}

	test("load applies FAIL expiration level to signature crypto suite") {
		val config = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.FAIL,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN
		)
		val suite = signatureSuite(policy.load(null, config) as EtsiValidationPolicy).shouldNotBeNull()
		suite.algorithmsExpirationDateLevel shouldBe Level.FAIL
		suite.algorithmsExpirationDateAfterUpdateLevel shouldBe Level.WARN
	}
	
	test("load applies WARN expiration level to signature crypto suite") {
		val config = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.INFORM
		)
		val suite = signatureSuite(policy.load(null, config) as EtsiValidationPolicy).shouldNotBeNull()
		suite.algorithmsExpirationDateLevel shouldBe Level.WARN
		suite.algorithmsExpirationDateAfterUpdateLevel shouldBe Level.INFORM
	}
	
	test("load applies IGNORE expiration level to signature crypto suite") {
		val config = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.IGNORE,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.IGNORE
		)
		val suite = signatureSuite(policy.load(null, config) as EtsiValidationPolicy).shouldNotBeNull()
		suite.algorithmsExpirationDateLevel shouldBe Level.IGNORE
		suite.algorithmsExpirationDateAfterUpdateLevel shouldBe Level.IGNORE
	}
	
	test("load applies IGNORE to counter-signature crypto suite") {
		val config = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.IGNORE,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.IGNORE
		)
		val loaded = policy.load(null, config) as EtsiValidationPolicy
		val suite = loaded.getSignatureCryptographicConstraint(Context.COUNTER_SIGNATURE).shouldNotBeNull()
		suite.algorithmsExpirationDateLevel shouldBe Level.IGNORE
		suite.algorithmsExpirationDateAfterUpdateLevel shouldBe Level.IGNORE
	}
	
	test("load without constraints preserves DSS default expiry level FAIL") {
		signatureSuite(policy.load(null, null) as EtsiValidationPolicy)
			.shouldNotBeNull()
			.algorithmsExpirationDateLevel shouldBe Level.FAIL
	}
	
	test("load without constraints preserves DSS default expiry level after update WARN") {
		signatureSuite(policy.load(null, null) as EtsiValidationPolicy)
			.shouldNotBeNull()
			.algorithmsExpirationDateAfterUpdateLevel shouldBe Level.WARN
	}
	
	/**
	 * A policy file holding the default ETSI policy with its algorithm expiry levels set to [level]
	 * and [levelAfterUpdate] in place of `FAIL` and `WARN`.
	 */
	fun policyFileWithLevels(level: String, levelAfterUpdate: String): File {
		val xml = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
		val tag = Regex("<AlgoExpirationDate [^>]*>").find(xml).shouldNotBeNull().value
		val changed = tag.replace(" Level=\"FAIL\"", " Level=\"$level\"")
			.replace(" LevelAfterUpdate=\"WARN\"", " LevelAfterUpdate=\"$levelAfterUpdate\"")
		changed shouldNotBe tag
		return tempfile(suffix = ".xml").apply { writeText(xml.replace(tag, changed)) }
	}
	
	/**
	 * The expiry levels, before and after the policy update date, of the signature suite of the
	 * policy [file] holds, or of the default policy when it is null, under [constraints].
	 */
	fun levelsUnder(file: File?, constraints: AlgorithmConstraintsConfig): Pair<Level?, Level?> {
		val suite = signatureSuite(policy.load(file, constraints) as EtsiValidationPolicy).shouldNotBeNull()
		return suite.algorithmsExpirationDateLevel to suite.algorithmsExpirationDateAfterUpdateLevel
	}
	
	test("a custom policy file keeps its own expiry levels under constraints that set none") {
		val file = policyFileWithLevels(level = "INFORM", levelAfterUpdate = "FAIL")
		val constraints = AlgorithmConstraintsConfig(
			policyUpdateDate = "2026-11-12",
			expirationDateOverrides = mapOf("SHA1" to "2020-01-01"),
		)
		
		levelsUnder(file, constraints) shouldBe (Level.INFORM to Level.FAIL)
	}
	
	test("a level the constraints set replaces a custom policy file's, and the other keeps the file's") {
		val file = policyFileWithLevels(level = "INFORM", levelAfterUpdate = "FAIL")
		
		val before = AlgorithmConstraintsConfig(expirationLevel = AlgorithmConstraintLevel.WARN)
		val afterUpdate = AlgorithmConstraintsConfig(expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN)
		
		levelsUnder(file, before) shouldBe (Level.WARN to Level.FAIL)
		levelsUnder(file, afterUpdate) shouldBe (Level.INFORM to Level.WARN)
	}
	
	test("a configuration that sets no level leaves a custom policy file its own levels once resolved") {
		val file = policyFileWithLevels(level = "INFORM", levelAfterUpdate = "FAIL")
		val constraints = ResolvedConfig.resolve(global = GlobalConfig(), profile = null, operationOverrides = null)
			.getOrNull().shouldNotBeNull().validation.algorithmConstraints
		
		levelsUnder(file, constraints) shouldBe (Level.INFORM to Level.FAIL)
	}
	
	test("the default policy keeps its FAIL and WARN levels under constraints that set none") {
		levelsUnder(null, AlgorithmConstraintsConfig(policyUpdateDate = "2026-11-12")) shouldBe
			(Level.FAIL to Level.WARN)
	}
	
	test("load writes the policyUpdateDate of a server's configuration into the policy") {
		val config = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.FAIL,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN,
			policyUpdateDate = "2030-01-01"
		)
		val suite = signatureSuite(policy.load(null, config) as EtsiValidationPolicy).shouldNotBeNull()
		val updateDate = suite.cryptographicSuiteUpdateDate.shouldNotBeNull()
		val cal = Calendar.getInstance().also { it.time = updateDate }
		cal.get(Calendar.YEAR) shouldBe 2030
		cal.get(Calendar.MONTH) shouldBe Calendar.JANUARY
		cal.get(Calendar.DAY_OF_MONTH) shouldBe 1
	}
	
	test("an override, ahead or passed, leaves the policy's update date and every other algorithm as they are") {
		val policyDate = AlgorithmExpirationChecker.DEFAULT_UPDATE_DATE
		val untouched = suiteWith(emptyMap())
		untouched.cryptographicSuiteUpdateDate.shouldNotBeNull().toInstant().toString().take(10) shouldBe
			policyDate.toString()
		
		listOf(policyDate + DatePeriod(days = 10), policyDate + DatePeriod(years = 40)).forEach { date ->
			val suite = suiteWith(mapOf("SHA224" to date.toString(), "RSA:1900" to date.toString()))
			
			suite.cryptographicSuiteUpdateDate shouldBe untouched.cryptographicSuiteUpdateDate
			CryptographicSuiteUtils.getExpirationDate(suite, DigestAlgorithm.SHA224) shouldNotBe
				CryptographicSuiteUtils.getExpirationDate(untouched, DigestAlgorithm.SHA224)
			DigestAlgorithm.entries.filterNot { it == DigestAlgorithm.SHA224 }.forEach { digest ->
				CryptographicSuiteUtils.getExpirationDate(suite, digest) shouldBe
					CryptographicSuiteUtils.getExpirationDate(untouched, digest)
			}
			expiryIn(suite, SignatureAlgorithm.RSA_SHA256, 2048) shouldBe date.toString()
			listOf(
				SignatureAlgorithm.RSA_SHA256 to 1024,
				SignatureAlgorithm.ECDSA_SHA256 to 224,
				SignatureAlgorithm.DSA_SHA256 to 2048,
			).forEach { (algorithm, size) ->
				expiryIn(suite, algorithm, size) shouldBe expiryIn(untouched, algorithm, size)
			}
		}
	}
	
	test("load applies expirationDateOverrides to JAXB Algo entries") {
		val config = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.FAIL,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN,
			expirationDateOverrides = mapOf("RIPEMD160" to "2040-01-01")
		)
		val loaded = policy.load(null, config) as EtsiValidationPolicy
		val algoEntry = loaded.cryptographic?.algoExpirationDate?.algos
			?.find { it.value == "RIPEMD160" }
		algoEntry.shouldNotBeNull()
		algoEntry.date shouldBe "2040-01-01"
	}
	
	test("load inserts new Algo entry when override targets algorithm not in default policy") {
		(policy.load(null, null) as EtsiValidationPolicy).cryptographic?.algoExpirationDate?.algos.orEmpty()
			.none { it.value == "MD2" } shouldBe true
		val config = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.FAIL,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN,
			expirationDateOverrides = mapOf("MD2" to "2035-06-01")
		)
		val loaded = policy.load(null, config) as EtsiValidationPolicy
		val algoEntry = loaded.cryptographic?.algoExpirationDate?.algos
			?.find { it.value == "MD2" }
		algoEntry.shouldNotBeNull()
		algoEntry.date shouldBe "2035-06-01"
	}
	
	test("without overrides DSS dates RSA and ECDSA keys by their size") {
		expiry(SignatureAlgorithm.RSA_SHA256, 1024) shouldBe "2019-10-01"
		expiry(SignatureAlgorithm.RSA_SHA256, 2048) shouldBe "2027-01-01"
		expiry(SignatureAlgorithm.RSA_SHA256, 3072) shouldBe "2035-01-01"
		expiry(SignatureAlgorithm.ECDSA_SHA256, 224) shouldBe "2021-10-01"
		expiry(SignatureAlgorithm.ECDSA_SHA256, 256).shouldBeNull()
	}
	
	test("an override for a hash algorithm sets its date, later or earlier") {
		digestExpiry(DigestAlgorithm.SHA1, mapOf("SHA1" to "2030-12-31")) shouldBe "2030-12-31"
		digestExpiry(DigestAlgorithm.SHA224, mapOf("SHA224" to "2026-01-01")) shouldBe "2026-01-01"
	}
	
	test("an override for a SHA-3 algorithm sets its date under its constant and under the policy's name") {
		digestExpiry(DigestAlgorithm.SHA3_256, mapOf("SHA3_256" to "2030-12-31")) shouldBe "2030-12-31"
		digestExpiry(DigestAlgorithm.SHA3_256, mapOf("SHA3-256" to "2031-06-30")) shouldBe "2031-06-30"
		expiryEntries(mapOf("SHA3_512" to "2030-12-31")).none { it.value == "SHA3_512" } shouldBe true
	}

	test("an override with a key size moves only that tier, for the keys it is the latest tier of") {
		val overrides = mapOf("RSA:1900" to "2030-12-31")
		
		expiry(SignatureAlgorithm.RSA_SHA256, 1024, overrides) shouldBe "2019-10-01"
		expiry(SignatureAlgorithm.RSA_SHA256, 2048, overrides) shouldBe "2030-12-31"
		expiry(SignatureAlgorithm.RSA_SHA256, 3072, overrides) shouldBe "2035-01-01"
	}
	
	test("an override with a key size can move its tier's date earlier") {
		val overrides = mapOf("RSA:1900" to "2026-06-01")
		
		expiry(SignatureAlgorithm.RSA_SHA256, 2048, overrides) shouldBe "2026-06-01"
		expiry(SignatureAlgorithm.RSA_SHA256, 3072, overrides) shouldBe "2035-01-01"
	}
	
	test("an override with a key size the policy has no tier for adds that tier") {
		val overrides = mapOf("RSA:2048" to "2030-12-31")
		
		expiry(SignatureAlgorithm.RSA_SHA256, 1024, overrides) shouldBe "2019-10-01"
		expiry(SignatureAlgorithm.RSA_SHA256, 2000, overrides) shouldBe rsaExpiry
		expiry(SignatureAlgorithm.RSA_SHA256, 2048, overrides) shouldBe "2030-12-31"
	}
	
	test("an override without a key size never accepts a weak key again") {
		val overrides = mapOf("RSA" to "2030-12-31")
		
		expiry(SignatureAlgorithm.RSA_SHA256, 1024, overrides) shouldBe "2019-10-01"
		expiry(SignatureAlgorithm.RSA_SHA256, 2048, overrides) shouldBe rsaExpiry
		expiry(SignatureAlgorithm.RSA_SHA256, 3072, overrides) shouldBe "2030-12-31"
	}
	
	test("an override without a key size gives its date to every tier that ends later") {
		val overrides = mapOf("RSA" to "2026-06-01")
		
		expiry(SignatureAlgorithm.RSA_SHA256, 1024, overrides) shouldBe "2019-10-01"
		expiry(SignatureAlgorithm.RSA_SHA256, 2048, overrides) shouldBe "2026-06-01"
		expiry(SignatureAlgorithm.RSA_SHA256, 3072, overrides) shouldBe "2026-06-01"
	}
	
	test("an override without a key size dates a tier that never expired") {
		val overrides = mapOf("ECDSA" to "2030-01-01")
		
		expiry(SignatureAlgorithm.ECDSA_SHA256, 224, overrides) shouldBe "2021-10-01"
		expiry(SignatureAlgorithm.ECDSA_SHA256, 256, overrides) shouldBe "2030-01-01"
	}
	
	test("an override without a key size also bounds the tiers that overrides with one set, in either order") {
		val capFirst = linkedMapOf("RSA" to "2026-06-01", "RSA:3000" to "2040-01-01", "RSA:4096" to "2045-01-01")
		val capLast = linkedMapOf("RSA:3000" to "2040-01-01", "RSA:4096" to "2045-01-01", "RSA" to "2026-06-01")
		
		listOf(capFirst, capLast).forEach { overrides ->
			expiry(SignatureAlgorithm.RSA_SHA256, 3072, overrides) shouldBe "2026-06-01"
			expiry(SignatureAlgorithm.RSA_SHA256, 4096, overrides) shouldBe "2026-06-01"
		}
	}
	
	test("an override whose key size is not a positive number changes nothing") {
		val overrides = mapOf(
			"RSA:abc" to "2040-01-01",
			"RSA:0" to "2040-01-01",
			"RSA:-1" to "2040-01-01",
			"RSA:" to "2040-01-01",
		)
		
		expiry(SignatureAlgorithm.RSA_SHA256, 1024, overrides) shouldBe "2019-10-01"
		expiry(SignatureAlgorithm.RSA_SHA256, 2048, overrides) shouldBe rsaExpiry
		expiryEntries(overrides).none { it.value?.contains(':') == true || (it.size ?: 1) < 1 } shouldBe true
	}
	
	test("an override without a key size whose date is not in the form YYYY-MM-DD caps nothing") {
		val overrides = mapOf("RSA" to "31.12.2026")
		
		expiry(SignatureAlgorithm.RSA_SHA256, 2048, overrides) shouldBe rsaExpiry
		expiry(SignatureAlgorithm.RSA_SHA256, 3072, overrides) shouldBe "2035-01-01"
	}
	
	test("an override without a key size caps an algorithm under any spelling DSS reads it by") {
		val plain = mapOf("PLAIN_ECDSA" to "2026-06-01")
		val ec = mapOf("EC" to "2026-06-01")
		
		expiry(SignatureAlgorithm.PLAIN_ECDSA_SHA256, 160, plain) shouldBe "2012-08-01"
		expiry(SignatureAlgorithm.PLAIN_ECDSA_SHA256, 224, plain) shouldBe "2021-10-01"
		expiry(SignatureAlgorithm.PLAIN_ECDSA_SHA256, 256, plain) shouldBe "2026-06-01"
		expiry(SignatureAlgorithm.ECDSA_SHA256, 224, ec) shouldBe "2021-10-01"
		expiry(SignatureAlgorithm.ECDSA_SHA256, 256, ec) shouldBe "2026-06-01"
		expiryEntries(plain).none { it.value == "PLAIN_ECDSA" } shouldBe true
		expiryEntries(ec).none { it.value == "EC" } shouldBe true
	}
	
	test("an override with a key size finds its tier under any spelling DSS reads the algorithm by") {
		val overrides = mapOf("RSASSA_PSS:1900" to "2026-06-01")
		
		expiry(SignatureAlgorithm.RSA_SSA_PSS_SHA256_MGF1, 2048, overrides) shouldBe "2026-06-01"
		expiryEntries(overrides).none { it.value == "RSASSA_PSS" } shouldBe true
	}
	
	test("a tier an override adds is spelled the way the policy spells the algorithm") {
		expiryEntries(mapOf("RSASSA_PSS:4096" to "2040-01-01")).single { it.size == 4096 }.value shouldBe "RSASSA-PSS"
	}
	
	test("an override for RSA leaves RSASSA-PSS keys alone") {
		expiry(SignatureAlgorithm.RSA_SSA_PSS_SHA256_MGF1, 2048, mapOf("RSA" to "2026-06-01")) shouldBe
			dates.expiryOf2048Bits("RSASSA-PSS").toString()
	}
	
	test("a date is written in the date format the policy names, and one written in that format is passed over") {
		val xml = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
		val slashed = xml.replace("Format=\"yyyy-MM-dd\"", "Format=\"yyyy/MM/dd\"")
			.replace(Regex("""Date="(\d{4})-(\d{2})-(\d{2})""""), "Date=\"\$1/\$2/\$3\"")
		slashed shouldNotBe xml
		val file = tempfile(suffix = ".xml").apply { writeText(slashed) }

		/** The default policy, dated with slashes, loaded with [constraints] applied. */
		fun loadSlashed(constraints: AlgorithmConstraintsConfig): EtsiValidationPolicy =
			policy.load(file, constraints) as EtsiValidationPolicy

		/** The day a 2048-bit RSA key stops being acceptable in the slashed policy under [overrides]. */
		fun slashedExpiry(overrides: Map<String, String>): String? {
			val loaded = loadSlashed(AlgorithmConstraintsConfig(expirationDateOverrides = overrides))
			return expiryIn(signatureSuite(loaded).shouldNotBeNull(), SignatureAlgorithm.RSA_SHA256, 2048)
		}

		slashedExpiry(emptyMap()) shouldBe rsaExpiry
		slashedExpiry(mapOf("RSA" to "2026-06-01")) shouldBe "2026-06-01"
		slashedExpiry(mapOf("RSA:1900" to "2030-12-31")) shouldBe "2030-12-31"
		slashedExpiry(mapOf("RSA" to "2026/06/01")) shouldBe rsaExpiry
		slashedExpiry(mapOf("RSA:1900" to "2030/12/31")) shouldBe rsaExpiry
		loadSlashed(AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("MD2" to "2035-06-01")))
			.cryptographic?.algoExpirationDate?.algos.orEmpty().single { it.value == "MD2" }.date shouldBe "2035/06/01"
		val updated = signatureSuite(loadSlashed(AlgorithmConstraintsConfig(policyUpdateDate = "2030-01-01")))
			.shouldNotBeNull()
		val updateDate = updated.cryptographicSuiteUpdateDate.shouldNotBeNull()
		Instant.fromEpochMilliseconds(updateDate.time).toString().take(10) shouldBe "2030-01-01"
	}

	test("a policy whose date format cannot read back the day it writes takes no override and no update date") {
		val xml = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
		val constraints = AlgorithmConstraintsConfig(
			policyUpdateDate = "2030-06-15",
			expirationDateOverrides = mapOf("RSA:1900" to "2030-12-31", "RSA" to "2026-06-01", "MD2" to "2035-06-01"),
		)
		for (format in listOf("", "yyyy")) {
			val changed = xml.replace("Format=\"yyyy-MM-dd\"", "Format=\"$format\"")
			changed shouldNotBe xml
			val file = tempfile(suffix = ".xml").apply { writeText(changed) }

			val expirations = (policy.load(file, constraints) as EtsiValidationPolicy)
				.cryptographic?.algoExpirationDate.shouldNotBeNull()

			expirations.updateDate shouldBe dates.updateDate.toString()
			expirations.algos.filter { it.value == "RSA" }.map { it.date } shouldBe
				(policy.load(file, null) as EtsiValidationPolicy).cryptographic?.algoExpirationDate.shouldNotBeNull()
					.algos.filter { it.value == "RSA" }.map { it.date }
			expirations.algos.none { it.value == "MD2" } shouldBe true
		}
	}

	test("a policy whose date format holds only the year takes a date on the first day of a year") {
		val xml = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
		val yearly = xml.replace("Format=\"yyyy-MM-dd\"", "Format=\"yyyy\"")
		val file = tempfile(suffix = ".xml").apply { writeText(yearly) }
		val constraints = AlgorithmConstraintsConfig(
			policyUpdateDate = "2030-01-01",
			expirationDateOverrides = mapOf("MD2" to "2035-01-01"),
		)

		val expirations = (policy.load(file, constraints) as EtsiValidationPolicy)
			.cryptographic?.algoExpirationDate.shouldNotBeNull()

		expirations.updateDate shouldBe "2030"
		expirations.algos.single { it.value == "MD2" }.date shouldBe "2035"
	}

	test("a date is written as the day it names whatever the JVM's default time zone") {
		val original = TimeZone.getDefault()
		val days = try {
			listOf("America/New_York", "Pacific/Kiritimati").map { zone ->
				TimeZone.setDefault(TimeZone.getTimeZone(zone))
				val updated = policy.load(null, AlgorithmConstraintsConfig(policyUpdateDate = "2030-06-15"))
					as EtsiValidationPolicy
				digestExpiry(DigestAlgorithm.SHA1, mapOf("SHA1" to "2027-12-31")) to
					updated.cryptographic?.algoExpirationDate?.updateDate
			}
		} finally {
			TimeZone.setDefault(original)
		}

		days shouldBe List(2) { "2027-12-31" to "2030-06-15" }
	}

	test("an override whose date is not in the form YYYY-MM-DD leaves the date the policy holds") {
		digestExpiry(DigestAlgorithm.SHA1, emptyMap()) shouldBe "2012-08-01"
		for (date in listOf("2027", "31.12.2027", "2027-02-30", "2027/12/31")) {
			digestExpiry(DigestAlgorithm.SHA1, mapOf("SHA1" to date)) shouldBe "2012-08-01"
			expiry(SignatureAlgorithm.RSA_SHA256, 2048, mapOf("RSA:1900" to date)) shouldBe rsaExpiry
			expiryEntries(mapOf("MD2" to date)).none { it.value == "MD2" } shouldBe true
			expiryEntries(mapOf("RSA:4096" to date)).none { it.size == 4096 } shouldBe true
		}
	}

	test("an update date that is not in the form YYYY-MM-DD leaves the date the policy holds") {
		val loaded =
			policy.load(null, AlgorithmConstraintsConfig(policyUpdateDate = "1.1.2030")) as EtsiValidationPolicy
		loaded.cryptographic?.algoExpirationDate?.updateDate shouldBe dates.updateDate.toString()
	}

	/** Run [block] and return the warnings [AdESPolicy] logged meanwhile. */
	fun warningsLoggedDuring(block: () -> Unit): List<String> {
		val logbackLogger = LoggerFactory.getLogger(AdESPolicy::class.java) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		try {
			block()
		} finally {
			logbackLogger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.filter { it.level == LogLevel.WARN }.map { it.formattedMessage }
	}

	test("a date that is not in the form YYYY-MM-DD is reported in the log, as the configuration gives it, escaped") {
		val warnings = warningsLoggedDuring {
			policy.load(
				null,
				AlgorithmConstraintsConfig(
					policyUpdateDate = "1.1.2030",
					expirationDateOverrides = mapOf("SHA\u001B1" to "2027\n", "RSA:1900" to "2030-12-31"),
				),
			)
		}

		warnings shouldBe listOf(
			"Ignoring the policy update date '1.1.2030': it is not a date in the form YYYY-MM-DD, " +
				"or the validation policy's date format cannot hold it",
			"Ignoring the expiration date override of SHA\\u001b1, '2027\\u000a': it is not a date in the form " +
				"YYYY-MM-DD, or the validation policy's date format cannot hold it",
		)
	}
	
	test("an override reaches the suites of the other validation contexts") {
		val config = AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("RSA:1900" to "2030-12-31"))
		val loaded = policy.load(null, config) as EtsiValidationPolicy
		
		listOf(
			loaded.getCertificateCryptographicConstraint(Context.SIGNATURE, SubContext.SIGNING_CERT),
			loaded.getSignatureCryptographicConstraint(Context.TIMESTAMP),
		).forEach { suite ->
			expiryIn(suite.shouldNotBeNull(), SignatureAlgorithm.RSA_SHA256, 2048) shouldBe "2030-12-31"
		}
	}
	
	test("a suite is that of the context asked for where a policy gives timestamps dates of their own") {
		val xml = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
		val section = xml.substringAfter("<Timestamp>").substringBefore("</BasicSignatureConstraints>")
		val dated = section.substringBeforeLast("<Cryptographic />") +
			"<Cryptographic Level=\"FAIL\"><AlgoExpirationDate Level=\"FAIL\" Format=\"yyyy-MM-dd\">" +
			"<Algo Date=\"2040-06-30\" Size=\"1900\">RSA</Algo></AlgoExpirationDate></Cryptographic>"
		val file = tempfile(suffix = ".xml").apply { writeText(xml.replace(section, dated)) }
		fun rsaExpiryIn(suite: CryptographicSuite?): String? =
			expiryIn(suite.shouldNotBeNull(), SignatureAlgorithm.RSA_SHA256, 2048)

		rsaExpiryIn(policy.cryptographicSuite(policyFile = file, context = Context.SIGNATURE)) shouldBe rsaExpiry
		rsaExpiryIn(policy.cryptographicSuite(policyFile = file, context = Context.TIMESTAMP)) shouldBe "2040-06-30"
		rsaExpiryIn(policy.cryptographicSuite(policyFile = file)) shouldBe "2040-06-30"
	}

	/** The expiration table a policy file gives a section of its own in [policyFileWithOwnTables]. */
	val ownTable = """<AlgoExpirationDate Level="INFORM" Format="dd.MM.yyyy" UpdateDate="01.02.2020">
		<Algo Date="01.08.2021">SHA1</Algo><Algo Date="01.03.2040" Size="1900">RSA</Algo></AlgoExpirationDate>"""

	/**
	 * A policy file that holds the default ETSI policy, in which each context the default leaves to the main
	 * `Cryptographic` section has [section] instead of its empty one.
	 */
	fun policyFileWithSections(section: String): File {
		val xml = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
		xml.split("<Cryptographic />").size shouldBe 14
		return tempfile(suffix = ".xml").apply { writeText(xml.replace("<Cryptographic />", section)) }
	}

	/** The suite DSS reads [loaded] by in each context a policy file can give a section of its own. */
	fun suitesOf(loaded: EtsiValidationPolicy): List<CryptographicSuite> =
		listOf(Context.SIGNATURE, Context.COUNTER_SIGNATURE, Context.TIMESTAMP, Context.REVOCATION).flatMap { context ->
			listOf(
				loaded.getSignatureCryptographicConstraint(context),
				loaded.getCertificateCryptographicConstraint(context, SubContext.SIGNING_CERT),
				loaded.getCertificateCryptographicConstraint(context, SubContext.CA_CERTIFICATE),
			)
		} + loaded.evidenceRecordCryptographicConstraint

	/** What DSS reads from [suite]: its levels, its update date, and the days SHA-1 and a 2048-bit RSA key expire. */
	fun expiryRules(suite: CryptographicSuite): List<Any?> = listOf(
		suite.algorithmsExpirationDateLevel,
		suite.algorithmsExpirationDateAfterUpdateLevel,
		suite.cryptographicSuiteUpdateDate?.let { Instant.fromEpochMilliseconds(it.time).toString().take(10) },
		CryptographicSuiteUtils.getExpirationDate(suite, DigestAlgorithm.SHA1)
			?.let { Instant.fromEpochMilliseconds(it.time).toString().take(10) },
		expiryIn(suite, SignatureAlgorithm.RSA_SHA256, 2048),
	)

	test("whatever the constraints set reaches each section with an expiration table of its own, in its format") {
		val file = policyFileWithSections("<Cryptographic>$ownTable</Cryptographic>")
		val constraints = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
			policyUpdateDate = "2026-11-12",
			expirationDateOverrides = mapOf("SHA1" to "2020-05-31", "RSA" to "2039-06-15"),
		)

		val loaded = policy.load(file, constraints) as EtsiValidationPolicy

		suitesOf(loaded).map(::expiryRules) shouldBe
			List(13) { listOf(Level.WARN, Level.FAIL, "2026-11-12", "2020-05-31", "2039-06-15") }
		expiryRules(signatureSuite(policy.load(null, constraints) as EtsiValidationPolicy)) shouldBe
			listOf(Level.WARN, Level.FAIL, "2026-11-12", "2020-05-31", rsaExpiry)
	}

	test("a section with an expiration table of its own keeps what the constraints leave unset") {
		val file = policyFileWithSections("<Cryptographic>$ownTable</Cryptographic>")

		listOf(
			AlgorithmConstraintsConfig() to
				listOf(Level.INFORM, Level.INFORM, "2020-02-01", "2021-08-01", "2040-03-01"),
			AlgorithmConstraintsConfig(expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN) to
				listOf(Level.INFORM, Level.WARN, "2020-02-01", "2021-08-01", "2040-03-01"),
			AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("SHA1" to "2030-01-01")) to
				listOf(Level.INFORM, Level.INFORM, "2020-02-01", "2030-01-01", "2040-03-01"),
		).forEach { (constraints, expected) ->
			val loaded = policy.load(file, constraints) as EtsiValidationPolicy

			suitesOf(loaded).map(::expiryRules) shouldBe List(13) { expected }
		}
	}

	test("a section without an expiration table of its own goes on reading the main one") {
		val file = policyFileWithSections("<Cryptographic Level=\"WARN\" />")
		val constraints = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.INFORM,
			policyUpdateDate = "2026-11-12",
			expirationDateOverrides = mapOf("SHA1" to "2020-05-31", "RSA:1900" to "2028-06-15"),
		)

		val loaded = policy.load(file, constraints) as EtsiValidationPolicy
		loaded.timestampConstraints.basicSignatureConstraints.cryptographic.algoExpirationDate.shouldBeNull()
		loaded.cryptographic.algoExpirationDate.algos.single { it.value == "SHA1" }.date = "2019-01-01"

		suitesOf(loaded).map(::expiryRules) shouldBe
			List(13) { listOf(Level.INFORM, Level.WARN, "2026-11-12", "2019-01-01", "2028-06-15") }
	}

	test("a date only one section's date format cannot hold is left out there alone, and reported once") {
		val file = policyFileWithSections("<Cryptographic>${ownTable.replace("dd.MM.yyyy", "yyyy")}</Cryptographic>")
		lateinit var loaded: EtsiValidationPolicy

		val warnings = warningsLoggedDuring {
			val constraints = AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("MD5" to "2027-06-15"))
			loaded = policy.load(file, constraints) as EtsiValidationPolicy
		}

		loaded.cryptographic.algoExpirationDate.algos.single { it.value == "MD5" }.date shouldBe "2027-06-15"
		loaded.timestampConstraints.basicSignatureConstraints.cryptographic.algoExpirationDate.algos
			.none { it.value == "MD5" } shouldBe true
		warnings shouldBe listOf(
			"Ignoring the expiration date override of MD5, '2027-06-15': it is not a date in the form YYYY-MM-DD, " +
				"or the validation policy's date format cannot hold it",
		)
	}
	
	test("disabled hash algorithm is removed from acceptable digest algorithms") {
		val loaded = policy.load(
			policyFile = null,
			disabledHashAlgorithms = setOf(HashAlgorithm.SHA256),
		) as EtsiValidationPolicy
		val suite = signatureSuite(loaded).shouldNotBeNull()
		suite.acceptableDigestAlgorithms.keys shouldNotContain DigestAlgorithm.SHA256
	}
	
	test("non-disabled hash algorithms remain in acceptable digest algorithms") {
		val loaded = policy.load(
			policyFile = null,
			disabledHashAlgorithms = setOf(HashAlgorithm.RIPEMD160),
		) as EtsiValidationPolicy
		val suite = signatureSuite(loaded).shouldNotBeNull()
		suite.acceptableDigestAlgorithms.keys shouldContain DigestAlgorithm.SHA256
		suite.acceptableDigestAlgorithms.keys shouldContain DigestAlgorithm.SHA384
	}
	
	test("multiple disabled hash algorithms are all removed") {
		val loaded = policy.load(
			policyFile = null,
			disabledHashAlgorithms = setOf(HashAlgorithm.SHA256, HashAlgorithm.SHA384),
		) as EtsiValidationPolicy
		val suite = signatureSuite(loaded).shouldNotBeNull()
		suite.acceptableDigestAlgorithms.keys shouldNotContain DigestAlgorithm.SHA256
		suite.acceptableDigestAlgorithms.keys shouldNotContain DigestAlgorithm.SHA384
		suite.acceptableDigestAlgorithms.keys shouldContain DigestAlgorithm.SHA512
	}
	
	test("disabled encryption algorithm is removed from acceptable encryption algorithms") {
		val loaded = policy.load(
			policyFile = null,
			disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA),
		) as EtsiValidationPolicy
		val suite = signatureSuite(loaded).shouldNotBeNull()
		encryptionAlgorithms(suite) shouldNotContain
				eu.europa.esig.dss.enumerations.EncryptionAlgorithm.DSA
	}
	
	test("non-disabled encryption algorithms remain in acceptable encryption algorithms") {
		val loaded = policy.load(
			policyFile = null,
			disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA),
		) as EtsiValidationPolicy
		val suite = signatureSuite(loaded).shouldNotBeNull()
		encryptionAlgorithms(suite) shouldContain
				eu.europa.esig.dss.enumerations.EncryptionAlgorithm.RSA
		encryptionAlgorithms(suite) shouldContain
				eu.europa.esig.dss.enumerations.EncryptionAlgorithm.ECDSA
	}
	
	test("multiple disabled encryption algorithms are all removed") {
		val loaded = policy.load(
			policyFile = null,
			disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA, EncryptionAlgorithm.RSA),
		) as EtsiValidationPolicy
		val suite = signatureSuite(loaded).shouldNotBeNull()
		encryptionAlgorithms(suite) shouldNotContain
				eu.europa.esig.dss.enumerations.EncryptionAlgorithm.DSA
		encryptionAlgorithms(suite) shouldNotContain
				eu.europa.esig.dss.enumerations.EncryptionAlgorithm.RSA
		encryptionAlgorithms(suite) shouldContain
				eu.europa.esig.dss.enumerations.EncryptionAlgorithm.ECDSA
	}
	
	test("disabled encryption algorithm is removed from global JAXB CryptographicConstraint") {
		val loaded = policy.load(
			policyFile = null,
			disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.RSA),
		) as EtsiValidationPolicy
		val globalAlgos = loaded.cryptographic?.acceptableEncryptionAlgo?.algos
		globalAlgos.shouldNotBeNull()
		globalAlgos.none { it.value == "RSA" } shouldBe true
	}
	
	test("a disabled encryption algorithm leaves a policy file under every spelling DSS reads it by") {
		val xml = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
		val respelled = xml.replace(
			"<Algo>PLAIN-ECDSA</Algo>",
			"<Algo>PLAIN-ECDSA</Algo><Algo>EdDSA</Algo><Algo>EC</Algo>",
		)
		respelled shouldNotBe xml
		val file = tempfile(suffix = ".xml").apply { writeText(respelled) }
		val disabled = setOf(EncryptionAlgorithm.EDDSA, EncryptionAlgorithm.ECDSA)
		
		val kept = signatureSuite(policy.load(file) as EtsiValidationPolicy).shouldNotBeNull()
		val stripped = signatureSuite(policy.load(file, disabledEncryptionAlgorithms = disabled) as EtsiValidationPolicy)
			.shouldNotBeNull()
		
		encryptionAlgorithms(kept) shouldContain eu.europa.esig.dss.enumerations.EncryptionAlgorithm.EDDSA
		encryptionAlgorithms(stripped) shouldNotContain eu.europa.esig.dss.enumerations.EncryptionAlgorithm.EDDSA
		encryptionAlgorithms(stripped) shouldNotContain eu.europa.esig.dss.enumerations.EncryptionAlgorithm.ECDSA
		encryptionAlgorithms(stripped) shouldContain eu.europa.esig.dss.enumerations.EncryptionAlgorithm.RSA
	}
	
	test("disabled encryption and constraints can be applied together") {
		val config = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.INFORM,
		)
		val loaded = policy.load(
			policyFile = null,
			algorithmConstraints = config,
			disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA),
		) as EtsiValidationPolicy
		val suite = signatureSuite(loaded).shouldNotBeNull()
		suite.algorithmsExpirationDateLevel shouldBe Level.WARN
		encryptionAlgorithms(suite) shouldNotContain
				eu.europa.esig.dss.enumerations.EncryptionAlgorithm.DSA
	}
	
	test("disabled hash algorithms are removed from global JAXB CryptographicConstraint") {
		val loaded = policy.load(
			policyFile = null,
			disabledHashAlgorithms = setOf(HashAlgorithm.SHA256),
		) as EtsiValidationPolicy
		val globalAlgos = loaded.cryptographic?.acceptableDigestAlgo?.algos
		globalAlgos.shouldNotBeNull()
		globalAlgos.none { it.value == "SHA256" } shouldBe true
	}
	
	test("disabled hash and constraints can be applied together") {
		val config = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.INFORM,
		)
		val loaded = policy.load(
			policyFile = null,
			algorithmConstraints = config,
			disabledHashAlgorithms = setOf(HashAlgorithm.SHA256),
		) as EtsiValidationPolicy
		val suite = signatureSuite(loaded).shouldNotBeNull()
		suite.algorithmsExpirationDateLevel shouldBe Level.WARN
		suite.acceptableDigestAlgorithms.keys shouldNotContain DigestAlgorithm.SHA256
	}
	
	test("disabled hash and encryption algorithms can be applied simultaneously") {
		val loaded = policy.load(
			policyFile = null,
			disabledHashAlgorithms = setOf(HashAlgorithm.SHA256),
			disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA),
		) as EtsiValidationPolicy
		val suite = signatureSuite(loaded).shouldNotBeNull()
		suite.acceptableDigestAlgorithms.keys shouldNotContain DigestAlgorithm.SHA256
		encryptionAlgorithms(suite) shouldNotContain
				eu.europa.esig.dss.enumerations.EncryptionAlgorithm.DSA
		suite.acceptableDigestAlgorithms.keys shouldContain DigestAlgorithm.SHA512
		encryptionAlgorithms(suite) shouldContain
				eu.europa.esig.dss.enumerations.EncryptionAlgorithm.RSA
	}
	
	test("empty disabled sets leave policy unchanged") {
		val baseline = policy.load(null) as EtsiValidationPolicy
		val loaded = policy.load(
			policyFile = null,
			disabledHashAlgorithms = emptySet(),
			disabledEncryptionAlgorithms = emptySet(),
		) as EtsiValidationPolicy
		val baselineSuite = signatureSuite(baseline).shouldNotBeNull()
		val loadedSuite = signatureSuite(loaded).shouldNotBeNull()
		loadedSuite.acceptableDigestAlgorithms shouldBe baselineSuite.acceptableDigestAlgorithms
		loadedSuite.acceptableSignatureAlgorithms shouldBe baselineSuite.acceptableSignatureAlgorithms
	}
})

