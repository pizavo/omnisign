package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.policy.CryptographicSuite
import eu.europa.esig.dss.model.policy.crypto.CryptographicSuiteEvaluation
import java.security.MessageDigest

/**
 * The dates archival renewal holds the algorithms of a document's timestamps to.
 *
 * @property suites The cryptographic suites of the default validation policy and of the custom policy file, if the
 *   configuration the document is judged under names one, each with the date overrides of that configuration. An
 *   algorithm has aged out once one of them says so, so a custom policy brings a renewal forward and never puts one
 *   off. `null` stands for a policy that cannot be loaded, by which no algorithm ages out.
 */
internal class RenewalAlgorithmDates(val suites: List<CryptographicSuite?>) {

	/**
	 * Stands for every algorithm the [suites] accept, with its key sizes and dates: policies that hold algorithms to
	 * the same dates share it, and any other date changes it. It covers the policies' own dates as well as the
	 * overrides, since a newer version of the default policy may date an algorithm earlier and a custom one may be
	 * edited. The severity of an expired algorithm is left out, as renewal does not depend on it. `null` while one of
	 * the policies cannot be loaded, as a verdict reached without its dates is not to be replayed.
	 *
	 * It is recorded with a cached verdict, which counts only while it is the same
	 * ([algorithmDates][cz.pizavo.omnisign.domain.model.result.RenewalCheckCacheEntry.algorithmDates]).
	 */
	val fingerprint: String? = suites.takeIf { null !in it }?.let { loaded ->
		val described = loaded.filterNotNull().joinToString("\n\n") { describe(it) }
		MessageDigest.getInstance("SHA-256").digest(described.encodeToByteArray()).toHexString()
	}

	/** Whether [suite] limits the digest and the signature algorithms at all, and every one it accepts, by name. */
	private fun describe(suite: CryptographicSuite): String {
		val algorithms = suite.acceptableDigestAlgorithms.map { (digest, evaluations) ->
			describe(digest.name, evaluations)
		} + suite.acceptableSignatureAlgorithms.map { (signature, evaluations) ->
			describe(signature.name, evaluations)
		}
		return algorithms.sorted().joinToString(
			separator = "\n",
			prefix = "${suite.limitsDigestAlgorithms()} ${suite.limitsSignatureAlgorithms()}\n",
		)
	}

	/** [algorithm] with the key sizes and dates of its [evaluations], in an order that does not depend on theirs. */
	private fun describe(algorithm: String, evaluations: Set<CryptographicSuiteEvaluation>): String =
		evaluations.map { evaluation ->
			val sizes = evaluation.parameterList.orEmpty().map { "${it.name} ${it.min}-${it.max}" }.sorted()
			"$sizes ${evaluation.validityStart?.time}-${evaluation.validityEnd?.time}"
		}.sorted().joinToString(prefix = "$algorithm: ")
}

/**
 * Whether the policy of this suite limits the digest algorithms it accepts. Where it sets no level for them, as a
 * custom policy may not, DSS makes no such check and accepts any, although the suite then lists none.
 */
internal fun CryptographicSuite.limitsDigestAlgorithms(): Boolean = acceptableDigestAlgorithmsLevel != null

/** Whether the policy of this suite limits the signature algorithms it accepts, as [limitsDigestAlgorithms] tells. */
internal fun CryptographicSuite.limitsSignatureAlgorithms(): Boolean = acceptableSignatureAlgorithmsLevel != null
