package cz.pizavo.omnisign.ades.policy

import cz.pizavo.omnisign.data.file.isReadableDataFile
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm
import eu.europa.esig.dss.enumerations.Level
import eu.europa.esig.dss.model.policy.CryptographicSuite
import eu.europa.esig.dss.model.policy.crypto.CryptographicSuiteEvaluation
import eu.europa.esig.dss.validation.policy.CryptographicSuiteUtils
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import java.util.Date
import kotlin.io.path.Path
import kotlin.time.Clock

/**
 * Judges the type and size of a key before it signs by the expiration dates that validation applies to
 * the signature it makes, so that a key validation would reject is refused before it signs, and one it
 * would warn about signs with that warning.
 *
 * The dates and levels are those of the suite [AdESPolicy.cryptographicSuite] builds for signatures: the
 * default ETSI policy's, with the user's overrides (`RSA`, `RSA:1900`) and levels on top. A custom
 * validation policy file is not read for them, as the check of the hash algorithm does not read it either
 * ([cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker]).
 *
 * Whether a policy lists the key's algorithm at all is another question, which [unlistedWarning] answers.
 *
 * @param adesPolicy Builds the suite.
 * @param clock Tells the time a key is judged at.
 */
class SigningKeyExpirationChecker(
	private val adesPolicy: AdESPolicy = AdESPolicy(),
	private val clock: Clock = Clock.System,
) {

	/**
	 * How a key of [keySize] bits that signs with [algorithm] has expired under [constraints], or `null`
	 * when it has not or the level that applies to it says nothing.
	 *
	 * As in validation, a key expires at 00:00 UTC of its date, and the level is the one for algorithms
	 * that expired after the policy's update when the date is later than that update, and otherwise the
	 * one for those that expired before it. FAIL refuses the key, WARN lets it sign with a warning, and
	 * the weaker levels say nothing. A key that signs with an algorithm the policy does not list, as EdDSA, has
	 * no date to expire on, which does not make its signature acceptable ([unlistedWarning]). A key whose size
	 * is not known, for which DSS gives 0 or a negative number, is not judged.
	 */
	@Suppress("ReturnCount")
	fun expiredKey(
		algorithm: EncryptionAlgorithm,
		keySize: Int,
		constraints: AlgorithmConstraintsConfig,
	): ExpiredSigningKey? {
		if (keySize <= 0) return null
		val suite = adesPolicy.cryptographicSuite(constraints, context = Context.SIGNATURE) ?: return null
		val expiry = expirationDate(suite, algorithm, keySize) ?: return null
		if (clock.now() < expiry.toKotlinInstant()) return null
		val level = if (suite.cryptographicSuiteUpdateDate?.before(expiry) == true) {
			suite.algorithmsExpirationDateAfterUpdateLevel
		} else {
			suite.algorithmsExpirationDateLevel
		}
		if (level != Level.FAIL && level != Level.WARN) return null
		return ExpiredSigningKey(
			date = expiry.toKotlinInstant().toLocalDateTime(TimeZone.UTC).date,
			refused = level == Level.FAIL,
		)
	}

	/**
	 * The warning that validators do not accept a signature made with [algorithm], or `null` when the validation
	 * policy that [validation] names lists it.
	 *
	 * DSS rejects a signature whose algorithm its policy does not list, however good the key is, and the default
	 * ETSI policy does not list EdDSA. Unlike the dates, the list is read from the user's own policy file, where
	 * one is set and can be read. Nothing is said when that file lists the algorithm, or gives its list a level
	 * weaker than WARN, so that validation says nothing about it either.
	 */
	fun unlistedWarning(algorithm: EncryptionAlgorithm, validation: ValidationConfig): LocalizableText? {
		val suite = customSuite(validation) ?: adesPolicy.cryptographicSuite(context = Context.SIGNATURE)
		val level = suite?.acceptableSignatureAlgorithmsLevel
		if (level != Level.FAIL && level != Level.WARN) return null
		if (suite.acceptableSignatureAlgorithms.keys.any { it.encryptionAlgorithm == algorithm }) return null
		return LocalizableText.of(MessageKey.SIGNING_KEY_TYPE_NOT_LISTED, algorithm.getName())
	}

	/** The suite of the policy file [validation] chooses, or `null` when it chooses none or one that cannot be used. */
	private fun customSuite(validation: ValidationConfig): CryptographicSuite? {
		if (validation.policyType != ValidationPolicyType.CUSTOM_FILE) return null
		return runCatching {
			Path(validation.customPolicyPath.orEmpty()).takeIf { it.isReadableDataFile() }
				?.let { adesPolicy.cryptographicSuite(policyFile = it.toFile(), context = Context.SIGNATURE) }
		}.getOrNull()
	}

	/**
	 * The date [suite] sets for a key of [keySize] bits that signs with [algorithm], or `null` when it
	 * sets none.
	 *
	 * DSS dates pairs of an encryption and a digest algorithm, and caps the date of a pair by its
	 * digest's. The latest date among the pairs is therefore the key's own, as the policy leaves digests
	 * without one; the digest that signs is judged on its own. A key smaller than every size the policy
	 * dates is weaker than all of them, so it has the date of the smallest, where DSS gives none and
	 * validation rejects it for its size.
	 */
	private fun expirationDate(suite: CryptographicSuite, algorithm: EncryptionAlgorithm, keySize: Int): Date? =
		suite.acceptableSignatureAlgorithms
			.filterKeys { it.encryptionAlgorithm == algorithm }
			.map { (pair, sizes) ->
				val datedSize = maxOf(keySize, sizes.minOf { it.smallestSize() })
				CryptographicSuiteUtils.getExpirationDate(suite, pair, datedSize) ?: return null
			}
			.maxOrNull()

	/** The smallest key this entry of the policy is for, 0 when it is for keys of every size. */
	private fun CryptographicSuiteEvaluation.smallestSize(): Int =
		parameterList.orEmpty().minOfOrNull { it.min ?: 0 } ?: 0
}
