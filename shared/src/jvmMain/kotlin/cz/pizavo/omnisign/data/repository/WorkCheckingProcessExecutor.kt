package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.validation.executor.signature.DefaultSignatureProcessExecutor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * DSS's default [DefaultSignatureProcessExecutor], which checks the current [DocumentWork] before it judges what
 * DSS found in the document and writes the reports.
 *
 * That last stage calls nothing back, and the certificates of the document decide how long two of its checks take,
 * which it makes for each certificate of each chain that reaches a trusted one:
 * - A tree of the policies that the chain allows. A certificate that allows any policy, and says so twice, doubles
 *   the tree of those above it.
 * - A comparison of every name that a certificate holds with every name that those above it allow or exclude.
 *
 * So the time that both take counts beforehand.
 */
open class WorkCheckingProcessExecutor : DefaultSignatureProcessExecutor() {

	override fun getDiagnosticData(): DiagnosticData = super.getDiagnosticData().also { data ->
		DocumentWork.current()?.let { checkChains(data, it) }
	}

	/** [DocumentWork.check] on [work] that it has the time for the chains of all signatures and what goes with them. */
	internal fun checkChains(data: DiagnosticData, work: DocumentWork) {
		val times = mutableMapOf<String, Duration>()
		var ahead = Duration.ZERO
		(data.allSignatures + data.timestampList + data.allRevocationData).forEach { token ->
			token.certificateChain.forEach { certificate ->
				ahead += times.getOrPut(certificate.id) { timeFor(listOf(certificate) + certificate.certificateChain) }
				work.check(ahead)
			}
		}
	}

	/** About how long both checks take for the first certificate of [chain], which stands below the others. */
	internal fun timeFor(chain: List<CertificateWrapper>): Duration = timeForPolicies(chain) + timeForNames(chain)

	/** About how long DSS takes for the tree of the policies of [chain]. */
	private fun timeForPolicies(chain: List<CertificateWrapper>): Duration {
		var nodes = 1.0
		var nanoseconds = 0.0
		chain.asReversed().forEach { certificate ->
			val policies = certificate.certificatePolicies
			val any = policies.count { it.value == ANY_POLICY }
			nanoseconds += NANOSECONDS_PER_POLICY_AND_NODE * policies.size * nodes
			nodes = policies.size - any + any * nodes
			nanoseconds += NANOSECONDS_PER_NODE * nodes
			if (nodes > MAX_NODES) return Duration.INFINITE
		}
		return nanoseconds.nanoseconds
	}

	/** About how long DSS takes to compare the names in [chain], those of the first and the limits of the others. */
	private fun timeForNames(chain: List<CertificateWrapper>): Duration {
		var limits = emptyList<String>()
		var nanoseconds = 0.0
		chain.asReversed().forEachIndexed { index, certificate ->
			if (index == chain.lastIndex) {
				val names = certificate.subjectAlternativeNames.map { it.value.orEmpty() }
				nanoseconds += nanosecondsToCompare(names + certificate.certificateDN.orEmpty(), limits)
			}
			val own = (certificate.permittedSubtrees + certificate.excludedSubtrees).map { it.value.orEmpty() }
			nanoseconds += nanosecondsToCompare(own, limits)
			limits = limits + own
		}
		return nanoseconds.nanoseconds
	}

	/** About how many nanoseconds DSS takes to compare each of [names] with each of [others]. */
	private fun nanosecondsToCompare(names: List<String>, others: List<String>): Double {
		/** The length of all [texts] together. */
		fun length(texts: List<String>) = texts.sumOf { it.length.toDouble() }
		return NANOSECONDS_PER_PAIR * names.size * others.size +
			NANOSECONDS_PER_CHARACTER * (names.size * length(others) + others.size * length(names))
	}

	companion object {
		private const val ANY_POLICY = "2.5.29.32.0"

		/** The most nodes that a tree of policies may have, which would fill the memory before the time is up. */
		private const val MAX_NODES = 100_000

		private const val NANOSECONDS_PER_POLICY_AND_NODE = 25.0
		private const val NANOSECONDS_PER_NODE = 1_500.0
		private const val NANOSECONDS_PER_PAIR = 4_000.0
		private const val NANOSECONDS_PER_CHARACTER = 10.0
	}
}
