package cz.pizavo.omnisign.di

import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.port.RenewalAlertSink
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
import cz.pizavo.omnisign.domain.port.RenewalLock
import cz.pizavo.omnisign.domain.port.RenewalRunRecordStore
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.koin.dsl.koinApplication
import org.koin.dsl.module

/**
 * Verifies that the shared JVM graph gives [RenewBatchUseCase] the [RenewalCheckCache] that its checks keep their
 * verdicts in, so that a run stores them when it ends. The use case runs without a cache too, so nothing else would
 * tell that the graph gives it none, and the last checks of every run would be made again by the next one.
 *
 * Every port the run reaches is a mock, so nothing touches the configuration, the lock or the cache of the machine.
 */
class JvmRenewalCheckCacheBindingTest : FunSpec({

	test("a renewal run of the graph flushes the check cache of the graph") {
		val cache = mockk<RenewalCheckCache>(relaxed = true)
		val ports = module {
			single<RenewalCheckCache> { cache }
			single<RenewalLock> { mockk { every { tryAcquire() } returns AutoCloseable {} } }
			single<RenewalRunRecordStore> { mockk(relaxed = true) }
			single<RenewalAlertSink> { mockk(relaxed = true) }
			single<ArchivingRepository> { mockk() }
			single<ConfigRepository> {
				mockk { coEvery { loadConfig() } returns AppConfig(global = GlobalConfig()).right() }
			}
		}
		val application = koinApplication { modules(appModule, jvmRepositoryModule, ports) }
		try {
			application.koin.get<RenewBatchUseCase>()(dryRun = true).shouldNotBeNull()

			verify(exactly = 1) { cache.flush() }
		} finally {
			application.close()
		}
	}
})
