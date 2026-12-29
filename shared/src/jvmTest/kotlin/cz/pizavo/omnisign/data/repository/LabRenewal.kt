package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.file.replaceStateFile
import cz.pizavo.omnisign.data.service.FileRenewalCheckCache
import cz.pizavo.omnisign.data.service.FileRenewalLock
import cz.pizavo.omnisign.data.service.FileRenewalRunRecordStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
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
import cz.pizavo.omnisign.domain.model.result.DocumentTimestampInfo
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
import java.io.IOException
import kotlin.io.path.name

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
	 * @param rival The server of another job, which renews the same document after this one.
	 * @param kept The folder with what the runs leave, for a course that goes on where another ended.
	 * @param remembersServers Whether the file with the timestamp servers can be written.
	 * @param bringsCertificates Whether the timestamps of [server] come with its certificates.
	 */
	suspend fun of(
		document: ByteArray,
		server: TestPki.Leaf,
		allowsExpired: Boolean = false,
		checksRevocation: Boolean = true,
		beside: ByteArray? = null,
		trustedList: String? = null,
		rival: TestPki.Leaf? = null,
		kept: File = newFolder(),
		remembersServers: Boolean = true,
		bringsCertificates: Boolean = true,
		follow: suspend Course.() -> Unit,
	) {
		LocalTestTsa.start(server.p12, lab.password, bringsCertificates = bringsCertificates).use { tsa ->
			val validation = ValidationConfig(
				useEuLotl = false, allowExpiredCertificate = allowsExpired, checkRevocation = checksRevocation,
				customTrustedLists = listOfNotNull(trustedList?.let { CustomTrustedListConfig("lab", it) }),
			)
			val global = GlobalConfig(validation = validation, timestampServer = TimestampServerConfig(url = tsa.url))
			rival?.let { LocalTestTsa.start(it.p12, lab.password) }.use { other ->
				Course(document, beside, tsa, other, global, kept, remembersServers).follow()
			}
		}
	}

	/** The renewal of one [document], and of another [beside] it if there is one, from the first run to the last. */
	inner class Course(
		document: ByteArray,
		beside: ByteArray?,
		private val tsa: LocalTestTsa,
		private val rival: LocalTestTsa?,
		global: GlobalConfig,
		private val kept: File,
		private val remembersServers: Boolean,
	) {
		/** The file that is renewed. */
		val file: File = File(newFolder(), "contract.pdf").apply { writeBytes(document) }

		private val resolved = ResolvedConfig.resolve(global, null, null).shouldBeRight()

		private val configuration = mockk<ConfigRepository>()

		init {
			val files = listOfNotNull(file, beside?.let { file.resolveSibling("later.pdf").apply { writeBytes(it) } })
			val job = RenewalJob("archive", files.map { literalRenewalGlob(it.absolutePath) })
			val profile = rival?.let { ProfileConfig("rival", timestampServer = TimestampServerConfig(url = it.url)) }
			val jobs = listOfNotNull(job, profile?.let { job.copy(name = it.name, profile = it.name) })
			val configured = AppConfig(
				global = global,
				profiles = listOfNotNull(profile).associateBy { it.name },
				renewalJobs = jobs.associateBy { it.name },
			)
			coEvery { configuration.getCurrentConfig() } returns configured
			coEvery { configuration.loadConfig() } returns configured.right()
		}

		/** The cache of the renewal checks as the last run left it. */
		private fun cache() = FileRenewalCheckCache(File(kept, "renewal-check-cache.json").toPath()) { target, text ->
			val isLost = !remembersServers && target.name == FileRenewalCheckCache.SERVER_FILE_NAME
			if (isLost) throw IOException("disk full") else replaceStateFile(target, text)
		}

		/** Have a run before the first have kept [certificate] as that of the timestamp server, and not trusted it. */
		fun doubt(certificate: ByteArray) = cache().keepDoubtedServer(tsa.url, listOf(certificate))

		/** Have an extension before have kept [certificates] as those of the timestamp server, which nobody trusted. */
		fun distrust(vararg certificates: TestPki.Leaf) =
			cache().keepUntrustedServer(tsa.url, certificates.map { it.certificate.encoded })

		/** What the renewal check says of the file. */
		suspend fun check(): OperationResult<RenewalAssessment> =
			lab.archiving(*trusted, cache = cache(), config = configuration)
				.needsArchivalRenewal(file.absolutePath, resolvedConfig = resolved)

		/** What the renewal check finds that the file needs. */
		suspend fun assess(): RenewalAssessment = check().shouldBeRight()

		/** What the dialog of an extension by hand is told of the file. */
		suspend fun inspect(): DocumentTimestampInfo = lab.archiving(*trusted, cache = cache(), config = configuration)
			.getDocumentTimestampInfo(file.readBytes(), resolved).shouldBeRight()

		/** What a user's own extension of the file to [level] makes of it, and how many timestamps it asks for. */
		suspend fun extend(
			level: SignatureLevel = PADES_BASELINE_LTA,
		): Pair<OperationResult<ArchivingResult>, Int> {
			val before = asked()
			val parameters = ArchivingParameters(file.readBytes(), file.name, level, resolved)
			val result = lab.archiving(*trusted, cache = cache(), config = configuration).extendDocument(parameters)
			result.onRight { isTried(it.outputBytes) shouldBe false }
			return result to asked() - before
		}

		/** How many timestamps the servers have been asked for so far. */
		private fun asked(): Int = listOfNotNull(tsa, rival).sumOf { it.requestedDigests.size }

		/** What the next run does, and how many timestamps it asks for. */
		suspend fun renew(): Pair<RenewJobResult, Int> =
			renewInAllJobs().let { (jobs, asked) -> jobs.single() to asked }

		/** What the next run does in each of its jobs, and how many timestamps it asks for. */
		suspend fun renewInAllJobs(): Pair<List<RenewJobResult>, Int> {
			val before = asked()
			val cache = cache()
			val repository = lab.archiving(*trusted, cache = cache, config = configuration)
			val run = RenewBatchUseCase(
				CheckArchivalRenewalUseCase(repository), ExtendDocumentUseCase(repository), configuration,
				FileRenewalLock(File(kept, "renewal.lock").toPath()),
				FileRenewalRunRecordStore(File(kept, "renewal-run.json").toPath()),
				renewalCheckCache = cache,
			)
			val jobs = run().shouldNotBeNull().jobs
			jobs.forEach(::checkNothingTried)
			return jobs to asked() - before
		}

		/** Check that neither what a run left, its [result] included, nor what the next one reads holds a trial. */
		private fun checkNothingTried(result: RenewJobResult) {
			listOf(file.parentFile, kept).flatMap { it.walkTopDown().filter(File::isFile) }
				.filter { isTried(it.readBytes()) }.shouldBeEmpty()
			cache().let { it.doubtedServer(tsa.url) + it.untrustedServer(tsa.url) }.filter(::isTried).shouldBeEmpty()
			result.toString() shouldNotContain standIn
		}
	}
}
