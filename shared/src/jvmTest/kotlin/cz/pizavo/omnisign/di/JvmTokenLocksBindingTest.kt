package cz.pizavo.omnisign.di

import cz.pizavo.omnisign.data.service.PcscMonitorService
import cz.pizavo.omnisign.data.service.Pkcs11CacheInvalidator
import cz.pizavo.omnisign.data.service.Pkcs11CandidateCollector
import cz.pizavo.omnisign.data.service.Pkcs11Discoverer
import cz.pizavo.omnisign.data.service.Pkcs11ProbeCache
import cz.pizavo.omnisign.data.service.Pkcs11Prober
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.dsl.koinApplication
import org.koin.dsl.module

/**
 * Verifies that the shared JVM graph has one [Pkcs11TokenLocks] and hands it to the [TokenService] and the
 * [Pkcs11SessionCache], so that a listing, an unlock and the closing of an idle session wait for a signature that
 * uses the same token.
 *
 * Both fall back to locks of their own when none are given, so a definition that left the shared ones out would
 * still resolve, and [JvmKoinGraphTest] would still pass. The signing repository has no such default. The
 * collaborators that would reach the PC/SC stack, the PKCS#11 libraries or the configuration on disk are mocks.
 */
class JvmTokenLocksBindingTest : FunSpec({

	/** The locks that [holder] was built with. */
	fun locksOf(holder: Any): Any =
		holder.javaClass.getDeclaredField("tokenLocks").apply { isAccessible = true }.get(holder)

	test("the token service and the session cache hold the token locks the graph shares") {
		val application = koinApplication {
			allowOverride(true)
			modules(
				jvmRepositoryModule,
				module {
					single<PasswordCallback> { mockk() }
					single<Pkcs11Prober> { mockk() }
					single<ConfigRepository> { mockk() }
					single { mockk<Pkcs11ProbeCache>() }
					single { mockk<Pkcs11CandidateCollector>() }
					single { mockk<Pkcs11Discoverer> { every { discoveryRunning } returns MutableStateFlow(false) } }
					single { mockk<Pkcs11CacheInvalidator>() }
					single { mockk<PcscMonitorService>() }
				},
			)
		}
		try {
			val shared = application.koin.get<Pkcs11TokenLocks>()

			locksOf(application.koin.get<TokenService>()) shouldBeSameInstanceAs shared
			locksOf(application.koin.get<Pkcs11SessionCache>()) shouldBeSameInstanceAs shared
		} finally {
			application.close()
		}
	}
})
