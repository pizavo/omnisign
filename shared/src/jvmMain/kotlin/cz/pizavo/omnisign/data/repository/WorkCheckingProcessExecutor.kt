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
 * That last stage calls back only for the lists of [WorkCheckingDiagnosticData], and the certificates of the
 * document decide how long two of its checks take, which it makes for each certificate of each chain that reaches a
 * trusted one:
 * - A tree of the policies that the chain allows. A certificate that allows any policy, and says so twice, doubles
 *   the tree of those above it. One that names another policy twice doubles the ways that lead down the tree, and
 *   DSS goes all of them.
 * - A comparison of every name that a certificate holds with every name that those above it allow or exclude.
 *
 * So the time that both take counts beforehand.
 */
open class WorkCheckingProcessExecutor : DefaultSignatureProcessExecutor() {

	override fun getDiagnosticData(): DiagnosticData {
		val work = DocumentWork.current() ?: return super.getDiagnosticData()
		return WorkCheckingDiagnosticData(jaxbDiagnosticData, work).also { checkChains(it, work) }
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

	/**
	 * About how long DSS takes for the tree of the policies of [chain].
	 *
	 * Each certificate adds a level. After each, DSS goes from the top of the tree to every node of every level, by
	 * every way that leads to it.
	 */
	private fun timeForPolicies(chain: List<CertificateWrapper>): Duration {
		var level = mapOf(ANY_POLICY to PolicyNodes(count = 1.0, ways = 1.0))
		var ways = 0.0
		var nanoseconds = 0.0
		chain.asReversed().forEach { certificate ->
			val policies = certificate.certificatePolicies.groupingBy { it.value }.eachCount()
			nanoseconds += NANOSECONDS_PER_POLICY_AND_NODE * policies.values.sum() * level.values.sumOf { it.count }
			level = levelBelow(level, policies)
			val nodes = level.values.sumOf { it.count }
			ways += level.values.sumOf { it.ways }
			nanoseconds += NANOSECONDS_PER_NODE * nodes + NANOSECONDS_PER_WAY * ways
			if (nodes > MAX_NODES || ways > MAX_WAYS) return Duration.INFINITE
		}
		return nanoseconds.nanoseconds
	}

	/**
	 * The nodes of each policy that a certificate adds to the tree below those of the level [above], where
	 * [policies] says how often the certificate names each policy.
	 *
	 * Each time it names a policy, that becomes one node, which stands below all nodes that allow the policy: those
	 * for the same one and those for any. Each time it allows any policy, every node gets one of its own kind below
	 * it.
	 */
	private fun levelBelow(above: Map<String, PolicyNodes>, policies: Map<String, Int>): Map<String, PolicyNodes> {
		val none = PolicyNodes(count = 0.0, ways = 0.0)
		val any = policies[ANY_POLICY] ?: 0
		return (policies.keys + above.keys).associateWith { policy ->
			val same = above[policy] ?: none
			val named = if (policy == ANY_POLICY) 0 else policies[policy] ?: 0
			val waysToAllowing = same.ways + (above[ANY_POLICY] ?: none).ways
			PolicyNodes(
				count = any * same.count + if (waysToAllowing > 0) named else 0,
				ways = any * same.ways + named * waysToAllowing,
			)
		}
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

	/**
	 * The nodes for one policy on one level of the tree.
	 *
	 * @property count How many there are.
	 * @property ways How many ways lead to them from the top.
	 */
	private class PolicyNodes(val count: Double, val ways: Double)

	companion object {
		private const val ANY_POLICY = "2.5.29.32.0"

		/** The most nodes that a tree of policies may have, which would fill the memory before the time is up. */
		private const val MAX_NODES = 100_000

		/** The most ways that may lead down a tree of policies. DSS would need hours for so many. */
		private const val MAX_WAYS = 1e12

		private const val NANOSECONDS_PER_POLICY_AND_NODE = 25.0
		private const val NANOSECONDS_PER_NODE = 1_500.0
		private const val NANOSECONDS_PER_WAY = 10.0
		private const val NANOSECONDS_PER_PAIR = 4_000.0
		private const val NANOSECONDS_PER_CHARACTER = 10.0
	}
}
