package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.FileRenewalLock
import cz.pizavo.omnisign.data.service.FileRenewalRunRecordStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.result.RenewJobResult
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.CheckArchivalRenewalUseCase
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.e2e.TestPki
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.matchers.nulls.shouldNotBeNull
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File

/**
 * Renews the documents of a [RevocationLab] as a scheduled renewal does: by one job, with a record that each run hands
 * on to the next, and with a timestamp server that counts what it is asked for.
 *
 * @param newFolder Gives a new, empty folder for a document or the record of its runs.
 * @param trusted The certificates in the trust store, each with its type.
 */
class LabRenewal(
	private val lab: RevocationLab,
	private val newFolder: () -> File,
	private vararg val trusted: Pair<TestPki.Leaf, TrustedCertificateType>,
) {
	/**
	 * Have [follow] renew [document] with the timestamps of [server], under a configuration that accepts signatures
	 * with an expired certificate if it [allowsExpired], and looks for revocation data if it [checksRevocation].
	 */
	suspend fun of(
		document: ByteArray,
		server: TestPki.Leaf,
		allowsExpired: Boolean = false,
		checksRevocation: Boolean = true,
		follow: suspend Course.() -> Unit,
	) {
		LocalTestTsa.start(server.p12, lab.password).use { tsa ->
			val validation = ValidationConfig(
				useEuLotl = false, allowExpiredCertificate = allowsExpired, checkRevocation = checksRevocation,
			)
			val global =
				GlobalConfig(validation = validation, timestampServer = TimestampServerConfig(url = tsa.url))
			Course(document, tsa, global, lab.archiving(*trusted)).follow()
		}
	}

	/** The renewal of one [document], from the first run to the last. */
	inner class Course(
		document: ByteArray,
		private val tsa: LocalTestTsa,
		global: GlobalConfig,
		private val repository: DssArchivingRepository,
	) {
		/** The file that is renewed. */
		val file: File = File(newFolder(), "contract.pdf").apply { writeBytes(document) }

		private val resolved = ResolvedConfig.resolve(global, null, null).shouldBeRight()

		private val run: RenewBatchUseCase

		init {
			val job = RenewalJob("archive", listOf(literalRenewalGlob(file.absolutePath)))
			val configured = AppConfig(global = global, renewalJobs = mapOf(job.name to job))
			val configuration = mockk<ConfigRepository>()
			coEvery { configuration.getCurrentConfig() } returns configured
			coEvery { configuration.loadConfig() } returns configured.right()
			val kept = newFolder()
			run = RenewBatchUseCase(
				CheckArchivalRenewalUseCase(repository), ExtendDocumentUseCase(repository), configuration,
				FileRenewalLock(File(kept, "renewal.lock").toPath()),
				FileRenewalRunRecordStore(File(kept, "renewal-run.json").toPath()),
			)
		}

		/** What the renewal check finds that the file needs. */
		suspend fun assess(): RenewalAssessment =
			repository.needsArchivalRenewal(file.absolutePath, resolvedConfig = resolved).shouldBeRight()

		/** What the next run does, and how many timestamps it asks for. */
		suspend fun renew(): Pair<RenewJobResult, Int> {
			val before = tsa.requestedDigests.size
			val result = run().shouldNotBeNull().jobs.single()
			return result to tsa.requestedDigests.size - before
		}
	}
}
