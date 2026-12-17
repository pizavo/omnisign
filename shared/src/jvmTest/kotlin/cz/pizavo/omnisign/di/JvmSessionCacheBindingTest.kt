package cz.pizavo.omnisign.di

import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.core.spec.style.FunSpec
import io.mockk.mockk
import io.mockk.verify
import org.koin.dsl.koinApplication

/**
 * Verifies that the shared JVM graph closes its [Pkcs11SessionCache] when Koin stops, so that a PKCS#11 token unlocked
 * in it is logged out then: the CLI stops Koin when a command ends, and Koin's Ktor plugin when the server stops. A
 * graph whose cache was never needed stops without fault. The unlocked session is a relaxed MockK
 * [AbstractSignatureTokenConnection], whose `close()` stands for the logout.
 */
class JvmSessionCacheBindingTest : FunSpec({

	test("stopping Koin closes the PKCS#11 sessions that the graph's cache holds") {
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val application = koinApplication { modules(jvmRepositoryModule) }
		application.koin.get<Pkcs11SessionCache>()
			.put("pkcs11-SN-A", Pkcs11SessionCache.CachedSession(token, emptyList()))

		application.close()

		verify(exactly = 1) { token.close() }
	}

	test("stopping Koin before the graph's cache was ever needed closes nothing and does not fail") {
		val application = koinApplication { modules(jvmRepositoryModule) }

		shouldNotThrowAny { application.close() }
	}
})
