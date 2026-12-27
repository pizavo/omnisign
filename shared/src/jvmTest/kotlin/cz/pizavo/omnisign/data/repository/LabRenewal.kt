package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.FileRenewalCheckCache
import cz.pizavo.omnisign.data.service.FileRenewalLock
import cz.pizavo.omnisign.data.service.FileRenewalRunRecordStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewJobResult
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.CheckArchivalRenewalUseCase
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.spi.DSSASN1Utils
import eu.europa.esig.dss.spi.DSSUtils
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File

/**
 * Renews the documents of a [RevocationLab] as a scheduled renewal does: by one job, each run with nothing but the
 * files that the ones before left, and with a timestamp server that counts what it is asked for.
 *
 * A renewal tries an extension with the timestamps of a [StandInTimestampServer] first. After every run and every
 * extension it is checked that nothing they leave, hand out or say holds a trace of one ([isTried]).
 *
 * @param newFolder Gives a new, empty folder for a document or for what the runs keep.
 * @param trusted The certificates in the trust store, each with its type.
 */
class LabRenewal(
	private val lab: RevocationLab,
	private val newFolder: () -> File,
	private vararg val trusted: Pair<TestPki.Leaf, TrustedCertificateType>,
) {
	/** The name of the server whose timestamps are only for a trial. */
	private val standIn =
		DSSASN1Utils.getHumanReadableName(DSSUtils.loadCertificate(StandInTimestampServer().anchor.der))

	/**
	 * Whether [bytes], a document or anything else, hold a timestamp or a certificate of a [StandInTimestampServer]. A
	 * document holds a timestamp in hexadecimal digits, with the certificate of the server in it.
	 */
	fun isTried(bytes: ByteArray): Boolean = bytes.toString(Charsets.ISO_8859_1).let { text ->
		standIn in text || text.contains(standIn.encodeToByteArray().toHexString(), ignoreCase = true)
	}

	/**
	 * Have [follow] renew [document] with the timestamps of [server], under a configuration that accepts signatures
	 * with an expired certificate if it [allowsExpired], and looks for revocation data if it [checksRevocation].
	 *
	 * @param beside Another document of the job, which is renewed after it.
	 * @param trustedList The address of a trusted list the configuration names.
	 */
	suspend fun of(
		document: ByteArray,
		server: TestPki.Leaf,
		allowsExpired: Boolean = false,
		checksRevocation: Boolean = true,
		beside: ByteArray? = null,
		trustedList: String? = null,
		follow: suspend Course.() -> Unit,
	) {
		LocalTestTsa.start(server.p12, lab.password).use { tsa ->
			val validation = ValidationConfig(
				useEuLotl = false, allowExpiredCertificate = allowsExpired, checkRevocation = checksRevocation,
				customTrustedLists = listOfNotNull(trustedList?.let { CustomTrustedListConfig("lab", it) }),
			)
			val global = GlobalConfig(validation = validation, timestampServer = TimestampServerConfig(url = tsa.url))
			Course(document, beside, tsa, global).follow()
		}
	}

	/** The renewal of one [document], and of another [beside] it if there is one, from the first run to the last. */
	inner class Course(
		document: ByteArray,
		beside: ByteArray?,
		private val tsa: LocalTestTsa,
		global: GlobalConfig,
	) {
		/** The file that is renewed. */
		val file: File = File(newFolder(), "contract.pdf").apply { writeBytes(document) }

		private val resolved = ResolvedConfig.resolve(global, null, null).shouldBeRight()

		private val kept = newFolder()

		private val configuration = mockk<ConfigRepository>()

		init {
			val files = listOfNotNull(file, beside?.let { file.resolveSibling("later.pdf").apply { writeBytes(it) } })
			val job = RenewalJob("archive", files.map { literalRenewalGlob(it.absolutePath) })
			val configured = AppConfig(global = global, renewalJobs = mapOf(job.name to job))
			coEvery { configuration.getCurrentConfig() } returns configured
			coEvery { configuration.loadConfig() } returns configured.right()
		}

		/** The cache of the renewal checks as the last run left it. */
		private fun cache() = FileRenewalCheckCache(File(kept, "renewal-check-cache.json").toPath())

		/** Have a run before the first have kept [certificate] as that of the timestamp server, and not trusted it. */
		fun doubt(certificate: ByteArray) = cache().keepDoubtedServer(tsa.url, listOf(certificate))

		/** What the renewal check finds that the file needs. */
		suspend fun assess(): RenewalAssessment = lab.archiving(*trusted)
			.needsArchivalRenewal(file.absolutePath, resolvedConfig = resolved).shouldBeRight()

		/** What a user's own extension of the file to [level] makes of it, and how many timestamps it asks for. */
		suspend fun extend(
			level: SignatureLevel = PADES_BASELINE_LTA,
		): Pair<OperationResult<ArchivingResult>, Int> {
			val before = tsa.requestedDigests.size
			val parameters = ArchivingParameters(file.readBytes(), file.name, level, resolved)
			val result = lab.archiving(*trusted).extendDocument(parameters)
			result.onRight { isTried(it.outputBytes) shouldBe false }
			return result to tsa.requestedDigests.size - before
		}

		/** What the next run does, and how many timestamps it asks for. */
		suspend fun renew(): Pair<RenewJobResult, Int> {
			val before = tsa.requestedDigests.size
			val cache = cache()
			val repository = lab.archiving(*trusted, cache = cache)
			val run = RenewBatchUseCase(
				CheckArchivalRenewalUseCase(repository), ExtendDocumentUseCase(repository), configuration,
				FileRenewalLock(File(kept, "renewal.lock").toPath()),
				FileRenewalRunRecordStore(File(kept, "renewal-run.json").toPath()),
				renewalCheckCache = cache,
			)
			val result = run().shouldNotBeNull().jobs.single()
			checkNothingTried(result)
			return result to tsa.requestedDigests.size - before
		}

		/** Check that neither what a run left, its [result] included, nor what the next one reads holds a trial. */
		private fun checkNothingTried(result: RenewJobResult) {
			listOf(file.parentFile, kept).flatMap { it.walkTopDown().filter(File::isFile) }
				.filter { isTried(it.readBytes()) }.shouldBeEmpty()
			cache().doubtedServer(tsa.url).filter(::isTried).shouldBeEmpty()
			result.toString() shouldNotContain standIn
		}
	}
}
