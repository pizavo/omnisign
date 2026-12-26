package io.kotest.provided

import cz.pizavo.omnisign.e2e.reuseTestKeyPairs
import io.kotest.core.config.AbstractProjectConfig
import io.kotest.core.extensions.Extension
import io.kotest.core.listeners.FinalizeSpecListener
import io.kotest.core.spec.Spec
import io.kotest.core.test.TestCase
import io.kotest.engine.test.TestResult
import io.mockk.clearAllMocks
import kotlin.reflect.KClass

/**
 * How Kotest runs this module's specs on the JVM. Kotest finds it by its name and package.
 *
 * It clears every mock once the spec that made it is over. MockK keeps a mock for as long as the process runs, with all
 * that it was called with, and the documents, certificates and reports that the specs hand to their mocks fill the
 * memory of a process that runs a hundred classes.
 *
 * It also hands the RSA key pairs that the spec was given to the next one.
 */
class ProjectConfig : AbstractProjectConfig() {

	override val extensions: List<Extension> = listOf(
		object : FinalizeSpecListener {
			override suspend fun finalizeSpec(kclass: KClass<out Spec>, results: Map<TestCase, TestResult>) {
				clearAllMocks()
				reuseTestKeyPairs()
			}
		},
	)
}
