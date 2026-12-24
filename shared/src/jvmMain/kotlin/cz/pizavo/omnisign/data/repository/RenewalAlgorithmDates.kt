package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.policy.CryptographicSuite
import eu.europa.esig.dss.model.policy.crypto.CryptographicSuiteEvaluation
import java.security.MessageDigest

/**
 * The dates archival renewal holds the algorithms of a document's timestamps to.
 *
 * @property suite The cryptographic suite of the validation policy with the date overrides of the configuration the
 *   document is judged under, or `null` when the policy cannot be loaded, in which case algorithm obsolescence is not
 *   evaluated.
 */
internal class RenewalAlgorithmDates(val suite: CryptographicSuite?) {

	/**
	 * Stands for every algorithm [suite] accepts, with its key sizes and dates: two suites that hold algorithms to the
	 * same dates share it, and any other date changes it. It covers the policy's own dates as well as the overrides,
	 * since a newer version of the policy may date an algorithm earlier. The severity of an expired algorithm is left
	 * out, as renewal does not depend on it. `null` without a [suite].
	 *
	 * It is recorded with a cached verdict, which counts only while it is the same
	 * ([algorithmDates][cz.pizavo.omnisign.domain.model.result.RenewalCheckCacheEntry.algorithmDates]).
	 */
	val fingerprint: String? = suite?.let { accepted ->
		val algorithms = accepted.acceptableDigestAlgorithms.map { (digest, evaluations) ->
			describe(digest.name, evaluations)
		} + accepted.acceptableSignatureAlgorithms.map { (signature, evaluations) ->
			describe(signature.name, evaluations)
		}
		MessageDigest.getInstance("SHA-256").digest(algorithms.sorted().joinToString("\n").encodeToByteArray())
			.toHexString()
	}

	/** [algorithm] with the key sizes and dates of its [evaluations], in an order that does not depend on theirs. */
	private fun describe(algorithm: String, evaluations: Set<CryptographicSuiteEvaluation>): String =
		evaluations.map { evaluation ->
			val sizes = evaluation.parameterList.orEmpty().map { "${it.name} ${it.min}-${it.max}" }.sorted()
			"$sizes ${evaluation.validityStart?.time}-${evaluation.validityEnd?.time}"
		}.sorted().joinToString(prefix = "$algorithm: ")
}
