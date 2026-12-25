package cz.pizavo.omnisign.domain.service

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate

/**
 * Verifies that [TimestampHashAlgorithmGuard] holds the hash algorithm of a configuration's timestamp
 * server to the rules of the signature's: refused when disabled or expired under a FAIL level, with
 * the user's expiration date overrides taking precedence over the policy's, allowed with a warning
 * when expired under a WARN level, and allowed silently under a level below it, or otherwise.
 */
class TimestampHashAlgorithmGuardTest : FunSpec({

	val guard = TimestampHashAlgorithmGuard(AlgorithmExpirationChecker())
	val today = LocalDate(2026, 12, 3)

	/**
	 * A configuration whose timestamp server, if [hash] is not `null`, digests with [hash], under
	 * [constraints] and with [disabled] hash algorithms.
	 */
	fun config(
		hash: HashAlgorithm?,
		constraints: AlgorithmConstraintsConfig = AlgorithmConstraintsConfig(),
		disabled: Set<HashAlgorithm> = emptySet(),
	): ResolvedConfig = ResolvedConfig.resolve(
		global = GlobalConfig(
			timestampServer = hash?.let { TimestampServerConfig(url = "https://tsa.example/tsr", hashAlgorithm = it) },
			disabledHashAlgorithms = disabled,
			validation = ValidationConfig(algorithmConstraints = constraints),
		),
		profile = null,
		operationOverrides = null,
	).getOrNull().shouldNotBeNull()

	test("a configuration without a timestamp server is never refused") {
		val warnings = mutableListOf<LocalizableText>()
		guard.refusal(config(null, disabled = setOf(HashAlgorithm.SHA512)), warnings, today).shouldBeNull()
		warnings.shouldBeEmpty()
	}

	test("every hash algorithm the policy has not expired is allowed without a warning") {
		for (hash in HashAlgorithm.entries.filter { it.expirationDate.let { date -> date == null || date > today } }) {
			val warnings = mutableListOf<LocalizableText>()
			guard.refusal(config(hash), warnings, today).shouldBeNull()
			warnings.shouldBeEmpty()
		}
	}

	test("a disabled hash algorithm is refused, naming it") {
		val refusal = guard.refusal(
			config(HashAlgorithm.SHA384, disabled = setOf(HashAlgorithm.SHA384)), mutableListOf(), today,
		).shouldNotBeNull()
		refusal.text shouldBe LocalizableText.of(MessageKey.CONFIG_TIMESTAMP_HASH_DISABLED, "SHA384")
		refusal.message shouldBe "Timestamp hash algorithm SHA384 is disabled in the configuration"
		refusal.details shouldBe "Choose another hash algorithm for the timestamp server, or enable SHA384."
	}

	test("a hash algorithm the policy expired is refused under the default levels, as RIPEMD-160 and Whirlpool are") {
		for (hash in listOf(HashAlgorithm.RIPEMD160, HashAlgorithm.WHIRLPOOL)) {
			val warnings = mutableListOf<LocalizableText>()
			val refusal = guard.refusal(config(hash), warnings, today).shouldNotBeNull()
			refusal.text shouldBe
					LocalizableText.of(MessageKey.TIMESTAMP_ALGORITHM_EXPIRED, hash.name, hash.expirationDate.toString())
			refusal.details shouldBe "Choose another hash algorithm for the timestamp server, or lower the algorithm " +
					"expiration level to WARN to override."
			warnings.shouldBeEmpty()
		}
	}

	test("an expired hash algorithm is allowed with a warning under a WARN level") {
		val warnings = mutableListOf<LocalizableText>()
		val lenient = AlgorithmConstraintsConfig(expirationLevel = AlgorithmConstraintLevel.WARN)
		guard.refusal(config(HashAlgorithm.RIPEMD160, lenient), warnings, today).shouldBeNull()
		warnings shouldContainExactly
				listOf(LocalizableText.of(MessageKey.TIMESTAMP_ALGORITHM_EXPIRED, "RIPEMD160", "2014-08-01"))
		warnings.single().english() shouldBe
				"Timestamp hash algorithm RIPEMD160 expired on 2014-08-01 per ETSI TS 119 312. " +
				"Timestamps made with it may fail validation."
	}

	test("an expired hash algorithm is allowed without a warning under a level below WARN") {
		for (level in listOf(AlgorithmConstraintLevel.INFORM, AlgorithmConstraintLevel.IGNORE)) {
			val warnings = mutableListOf<LocalizableText>()
			val silent = AlgorithmConstraintsConfig(expirationLevel = level)
			guard.refusal(config(HashAlgorithm.RIPEMD160, silent), warnings, today).shouldBeNull()
			warnings.shouldBeEmpty()
		}
	}

	test("an expiration date the user overrides is the one that counts, both ways") {
		val sha512Expired = AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("SHA512" to "2025-01-01"))
		guard.refusal(config(HashAlgorithm.SHA512, sha512Expired), mutableListOf(), today).shouldNotBeNull()
			.text shouldBe LocalizableText.of(MessageKey.TIMESTAMP_ALGORITHM_EXPIRED, "SHA512", "2025-01-01")

		val whirlpoolExtended = AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("WHIRLPOOL" to "2030-01-01"))
		guard.refusal(config(HashAlgorithm.WHIRLPOOL, whirlpoolExtended), mutableListOf(), today).shouldBeNull()
	}

	test("the disabled list is checked before the expiration date") {
		guard.refusal(
			config(HashAlgorithm.RIPEMD160, disabled = setOf(HashAlgorithm.RIPEMD160)), mutableListOf(), today,
		).shouldNotBeNull().text shouldBe LocalizableText.of(MessageKey.CONFIG_TIMESTAMP_HASH_DISABLED, "RIPEMD160")
	}
})
