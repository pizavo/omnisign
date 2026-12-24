package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.util.toKotlinInstant
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.Level
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.model.policy.CryptographicSuite
import eu.europa.esig.dss.model.policy.crypto.CryptographicSuiteEvaluation
import eu.europa.esig.dss.validation.policy.CryptographicSuiteUtils
import java.security.MessageDigest
import java.util.Date
import kotlin.time.Instant

/**
 * The dates archival renewal holds the algorithms of a document's timestamps to.
 *
 * @property suites The cryptographic suites of the default validation policy and of the custom policy file, if the
 *   configuration the document is judged under names one, each with the date overrides of that configuration. An
 *   algorithm has aged out once one of them says so, so a custom policy brings a renewal forward and never puts one
 *   off. `null` stands for a policy that cannot be loaded, by which no algorithm ages out.
 * @property unreadPolicyFile The path of the custom policy file the configuration names, when it could not be read
 *   and so its suite is missing from [suites]; `null` otherwise.
 */
internal class RenewalAlgorithmDates(val suites: List<CryptographicSuite?>, val unreadPolicyFile: String? = null) {

	/**
	 * Stands for every algorithm the [suites] accept, with its key sizes and dates: policies that hold algorithms to
	 * the same dates share it, and any other date changes it. It covers the policies' own dates as well as the
	 * overrides, since a newer version of the default policy may date an algorithm earlier and a custom one may be
	 * edited. Which of its questions a policy asks at all ([refuses]) counts too, but not how severe a refused
	 * algorithm is, as renewal does not depend on it. `null` while one of the policies cannot be loaded, as a verdict
	 * reached without its dates is not to be replayed.
	 *
	 * It is recorded with a cached verdict, which counts only while it is the same
	 * ([algorithmDates][cz.pizavo.omnisign.domain.model.result.RenewalCheckCacheEntry.algorithmDates]).
	 */
	val fingerprint: String? = suites.takeIf { null !in it }?.let { loaded ->
		val described = loaded.filterNotNull().joinToString("\n\n") { describe(it) }
		MessageDigest.getInstance("SHA-256").digest(described.encodeToByteArray()).toHexString()
	}

	/** Which questions [suite] asks of an algorithm, and every algorithm it accepts, by name. */
	private fun describe(suite: CryptographicSuite): String {
		val algorithms = suite.acceptableDigestAlgorithms.map { (digest, evaluations) ->
			describe(digest.name, evaluations)
		} + suite.acceptableSignatureAlgorithms.map { (signature, evaluations) ->
			describe(signature.name, evaluations)
		}
		return algorithms.sorted().joinToString(
			separator = "\n",
			prefix = "${questionsOf(suite)}\n",
		)
	}

	/**
	 * Which questions [suite] asks ([isAsked]), and whether its dates count, before its update date and after it. Where
	 * only the dates on one side count, the update date tells which these are and so counts too.
	 */
	private fun questionsOf(suite: CryptographicSuite): String {
		val datesCount = suite.algorithmsExpirationDateLevel != null
		val datesAfterUpdateCount = suite.algorithmsExpirationDateAfterUpdateLevel != null
		val questions = listOf(
			suite.acceptableDigestAlgorithmsLevel.isAsked(),
			suite.acceptableSignatureAlgorithmsLevel.isAsked(),
			suite.acceptableSignatureAlgorithmsMiniKeySizeLevel.isAsked(),
			suite.algorithmsExpirationDateLevel.isAsked(),
			datesCount,
			datesAfterUpdateCount,
		)
		val updated = suite.cryptographicSuiteUpdateDate?.takeIf { datesCount != datesAfterUpdateCount }
		return "$questions ${updated?.time}"
	}

	/** [algorithm] with the key sizes and dates of its [evaluations], in an order that does not depend on theirs. */
	private fun describe(algorithm: String, evaluations: Set<CryptographicSuiteEvaluation>): String =
		evaluations.map { evaluation ->
			val sizes = evaluation.parameterList.orEmpty().map { "${it.name} ${it.min}-${it.max}" }.sorted()
			"$sizes ${evaluation.validityStart?.time}-${evaluation.validityEnd?.time}"
		}.sorted().joinToString(prefix = "$algorithm: ")
}

/**
 * Whether DSS asks the question a policy gives this level. It leaves out one without a level, as a custom policy may
 * leave it, and one of the level `IGNORE`.
 */
private fun Level?.isAsked(): Boolean = this != null && this != Level.IGNORE

/**
 * Whether the policy of this suite does not accept [digest] at all, whatever the date.
 *
 * DSS asks up to three questions of an algorithm: whether the policy lists it, whether the key is large enough, and
 * whether it is accepted at the time. Each has a level of its own, which may leave it out ([isAsked]). An algorithm
 * the policy does not list is accepted at no time either, so the third question refuses it as the first does.
 */
internal fun CryptographicSuite.refuses(digest: DigestAlgorithm): Boolean =
	(acceptableDigestAlgorithmsLevel.isAsked() || algorithmsExpirationDateLevel.isAsked()) &&
		!CryptographicSuiteUtils.isDigestAlgorithmReliable(this, digest)

/**
 * Whether the policy of this suite does not accept [signature] with a key of [keySize] bits at all, whatever the date,
 * by the questions the other [refuses] describes. A key smaller than every size the policy accepts is accepted at no
 * time either, and an algorithm it does not list with no key, so each question refuses what the ones before it do.
 * A key size that is `null`, as DSS found none, is not judged, although DSS refuses it where it asks for one.
 */
internal fun CryptographicSuite.refuses(signature: SignatureAlgorithm, keySize: Int?): Boolean {
	val asksWithKeySize =
		acceptableSignatureAlgorithmsMiniKeySizeLevel.isAsked() || algorithmsExpirationDateLevel.isAsked()
	return when {
		!CryptographicSuiteUtils.isSignatureAlgorithmReliable(this, signature) ->
			acceptableSignatureAlgorithmsLevel.isAsked() || asksWithKeySize
		keySize == null -> false
		else -> asksWithKeySize &&
			!CryptographicSuiteUtils.isSignatureAlgorithmWithKeySizeReliable(this, signature, keySize)
	}
}

/** The instant [digest] expires under the policy of this suite, or `null` when the policy holds it to no date. */
internal fun CryptographicSuite.expirationOf(digest: DigestAlgorithm): Instant? =
	CryptographicSuiteUtils.getExpirationDate(this, digest)?.takeIf(::holdsAlgorithmsTo)?.toKotlinInstant()

/**
 * The instant [signature] with a key of [keySize] bits expires under the policy of this suite, or `null` when the
 * policy holds it to no date. It is no later than the date of the digest algorithm in [signature].
 */
internal fun CryptographicSuite.expirationOf(signature: SignatureAlgorithm, keySize: Int): Instant? =
	CryptographicSuiteUtils.getExpirationDate(this, signature, keySize)?.takeIf(::holdsAlgorithmsTo)?.toKotlinInstant()

/**
 * Whether the policy of this suite holds an algorithm it dates [expiration] to that date: whether it sets a level for
 * such a date, which is another one for a date after the policy's update date. A date counts at every level, `IGNORE`
 * included, although DSS does not ask for it then, as the document may be validated under other policies too.
 */
private fun CryptographicSuite.holdsAlgorithmsTo(expiration: Date): Boolean {
	val level = if (cryptographicSuiteUpdateDate?.before(expiration) == true) {
		algorithmsExpirationDateAfterUpdateLevel
	} else {
		algorithmsExpirationDateLevel
	}
	return level != null
}
