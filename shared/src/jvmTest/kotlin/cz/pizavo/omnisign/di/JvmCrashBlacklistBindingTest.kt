package cz.pizavo.omnisign.di

import cz.pizavo.omnisign.data.service.Pkcs11CrashBlacklist
import cz.pizavo.omnisign.data.service.Pkcs11ProbeCache
import cz.pizavo.omnisign.data.service.Pkcs11Prober
import cz.pizavo.omnisign.data.service.Pkcs11SubprocessProber
import cz.pizavo.omnisign.data.service.Pkcs11SubprocessResult
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.spyk
import io.mockk.unmockkAll
import org.koin.dsl.koinApplication

/**
 * Verifies that the shared JVM graph hands its [Pkcs11SubprocessProber] the [Pkcs11CrashBlacklist]
 * that its [Pkcs11ProbeCache] reads, so that the crashes of the probes discovery runs suppress a
 * library that keeps crashing.
 *
 * The prober records nothing when it is given no blacklist, so a definition that left it out would
 * still resolve, and [JvmKoinGraphTest] would still pass. The prober the graph builds is spied on
 * with its [Pkcs11SubprocessProber.runProbe] stubbed, so no probe subprocess starts.
 */
class JvmCrashBlacklistBindingTest : FunSpec({

	afterEach { unmockkAll() }

	test("the crashes the graph's prober sees are recorded in the blacklist the graph's probe cache reads") {
		val library = "/usr/lib/crashing-pkcs11.so"
		val application = koinApplication { modules(jvmRepositoryModule) }
		try {
			val prober = spyk(application.koin.get<Pkcs11Prober>().shouldBeInstanceOf<Pkcs11SubprocessProber>())
			every { prober.runProbe(any(), any()) } returns
					Pkcs11SubprocessResult.Crashed(pid = 400L, exitCode = 139, stderr = "SIGSEGV")

			repeat(3) { prober.probeIdentities(library) }

			application.koin.get<Pkcs11CrashBlacklist>().isCrashed(library).shouldBeTrue()
		} finally {
			application.close()
		}
	}
})
