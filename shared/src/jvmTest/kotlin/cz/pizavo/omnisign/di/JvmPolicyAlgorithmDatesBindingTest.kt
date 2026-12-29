package cz.pizavo.omnisign.di

import cz.pizavo.omnisign.ades.policy.DssPolicyAlgorithmDatesAdapter
import cz.pizavo.omnisign.domain.port.PolicyAlgorithmDatesPort
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.types.shouldBeInstanceOf
import org.koin.dsl.koinApplication

/**
 * Verifies that the shared JVM graph hands out the [PolicyAlgorithmDatesPort] that reads the validation policy, which
 * the desktop app looks up as an optional port and so would only miss in its settings.
 */
class JvmPolicyAlgorithmDatesBindingTest : FunSpec({

	test("the port of the algorithms' dates reads them from the validation policy of DSS") {
		val application = koinApplication { modules(appModule, jvmRepositoryModule) }
		try {
			application.koin.get<PolicyAlgorithmDatesPort>().shouldBeInstanceOf<DssPolicyAlgorithmDatesAdapter>()
		} finally {
			application.close()
		}
	}
})
