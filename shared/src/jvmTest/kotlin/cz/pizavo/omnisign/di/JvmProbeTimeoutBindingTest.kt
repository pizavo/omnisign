package cz.pizavo.omnisign.di

import cz.pizavo.omnisign.data.service.PcscMonitorService
import cz.pizavo.omnisign.data.service.Pkcs11CacheInvalidator
import cz.pizavo.omnisign.data.service.Pkcs11CandidateCollector
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsService
import cz.pizavo.omnisign.data.service.Pkcs11Discoverer
import cz.pizavo.omnisign.data.service.Pkcs11NoLoginCertProbe
import cz.pizavo.omnisign.data.service.Pkcs11ProbeCache
import cz.pizavo.omnisign.data.service.Pkcs11ProbeTimeout
import cz.pizavo.omnisign.data.service.Pkcs11Prober
import cz.pizavo.omnisign.data.service.Pkcs11SubprocessResult
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.io.File

/**
 * Verifies that the shared JVM graph hands the [TokenService] the [Pkcs11ProbeTimeout] it shares
 * with the other probe-spawning services, so the probe behind its no-login certificate listing is
 * killed after the configured `pkcs11ProbeTimeoutSeconds`, and hands the same holder to the
 * [Pkcs11DiagnosticsService], so the timeout a report applies reaches the services it calls.
 *
 * Both services fall back to a holder of their own when none is given, so a definition that
 * left the shared one out would still resolve, and [JvmKoinGraphTest] would still pass. The
 * collaborators that would reach the PC/SC stack, the PKCS#11 libraries or the configuration on
 * disk are replaced with mocks; the services are built by the graph's own definitions.
 */
class JvmProbeTimeoutBindingTest : FunSpec({

	test("the token service's no-login listing kills its probe after the timeout the graph shares") {
		val libraryPath = "/usr/lib/middleware-pkcs11.so"
		val prober = mockk<Pkcs11Prober> {
			every { runCertProbe(any(), any()) } returns Pkcs11SubprocessResult.Success(pid = 1L, stdout = "")
			every { parseIdentities(any(), any()) } returns emptyList()
		}
		val application = koinApplication {
			allowOverride(true)
			modules(
				jvmRepositoryModule,
				module {
					single<PasswordCallback> { mockk() }
					single<Pkcs11Prober> { prober }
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
			application.koin.get<Pkcs11ProbeTimeout>().update(42)
			application.koin.get<TokenService>().listCertificatesNoLogin(
				TokenInfo(
					id = "pkcs11-SN-A", name = "Card", type = TokenType.PKCS11,
					path = libraryPath, requiresPin = true, pkcs11SlotId = 1L,
				)
			)
		} finally {
			application.close()
		}

		verify(exactly = 1) { prober.runCertProbe(libraryPath, 42) }
	}

	test("the diagnostics service applies the configured probe timeout to the holder the graph shares") {
		val application = koinApplication {
			allowOverride(true)
			modules(
				jvmRepositoryModule,
				module {
					single<Pkcs11Prober> { mockk() }
					single<ConfigRepository> {
						mockk {
							coEvery { getCurrentConfig() } returns
								AppConfig(global = GlobalConfig(pkcs11ProbeTimeoutSeconds = 42))
						}
					}
					single {
						mockk<Pkcs11CandidateCollector> {
							every { discoverViaOs(any(), any()) } returns emptyList()
							every { collectCandidates(any(), any()) } returns emptyList()
						}
					}
					single { mockk<PcscMonitorService> { every { currentReaders() } returns emptyList() } }
					single { mockk<Pkcs11NoLoginCertProbe>() }
				},
			)
		}
		val sharedSeconds = try {
			application.koin.get<Pkcs11DiagnosticsService>()
				.runDiagnostics(appDataPkcs11Dir = File(System.getProperty("java.io.tmpdir"), "omnisign-no-drop-dir"))
			application.koin.get<Pkcs11ProbeTimeout>().seconds
		} finally {
			application.close()
		}

		sharedSeconds shouldBe 42
	}
})
