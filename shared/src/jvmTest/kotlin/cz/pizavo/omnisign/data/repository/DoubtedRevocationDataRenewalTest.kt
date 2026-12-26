package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.FileRenewalLock
import cz.pizavo.omnisign.data.service.FileRenewalRunRecordStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.ANY
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.CA
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus.Status
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.CheckArchivalRenewalUseCase
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import cz.pizavo.omnisign.e2e.LocalTestTsa
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies what renewal does with a document for which it cannot have all the revocation data.
 *
 * An archived signature may rest on data that validation doubts, such as the answer of an OCSP responder that may not
 * give any. Its archive timestamp sealed that before, and no renewal looks for more on its account, so it does not
 * keep a signature that was added later from being archived. When that one cannot have the data it needs itself, it
 * has to wait, and no timestamp is asked for in the meantime, as the document would not be kept.
 */
class DoubtedRevocationDataRenewalTest : FunSpec({

	timeout = 3.minutes.inWholeMilliseconds

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	val root = lab.authority("OmniSign Doubt Root CA")
	val otherRoot = lab.authority("OmniSign Doubt Other CA")
	val timestampRoot = lab.authority("OmniSign Doubt Timestamp CA")
	val sealingRoot = lab.authority("OmniSign Doubt Sealing CA")
	val stamper = lab.certificate("OmniSign Doubt Timestamp Server", timestampRoot, timeStamping = true)
	val sealer = lab.certificate("OmniSign Doubt Sealing Server", sealingRoot, timeStamping = true)
	val stranger = lab.certificate("OmniSign Doubt Stranger", otherRoot, ocspSigning = true)
	val trusted = arrayOf(root to ANY, otherRoot to CA, timestampRoot to ANY, sealingRoot to ANY)

	val tsa = autoClose(LocalTestTsa.start(stamper.p12, lab.password))

	/** Issues the certificates whose revocation list a test takes down. */
	val issuer = lab.authority("OmniSign Doubt Issuing CA", root)
	val first = lab.certificate("A First", issuer)
	val second = lab.certificate("B Second", root)
	val third = lab.certificate("C Third", otherRoot)

	/** A timestamp server whose certificate comes from the authority of [first]. */
	val sibling = lab.certificate("OmniSign Doubt Sibling Server", issuer, timeStamping = true)

	/** What publishes the revocation list of [issuer], and that of the authority above it. */
	val issuerList = lab.listPath(issuer)
	val rootList = lab.listPath(root)

	/** Every address that answers while nothing is taken down. */
	val published = lab.published.toMap()

	/** Have the addresses at [paths] give no answer, and all others answer as before. */
	fun takeDown(vararg paths: String) {
		lab.published.putAll(published)
		paths.forEach { lab.published.remove(it) }
	}

	/** An archived document of [first] whose only data about its certificate is the answer of [stranger]. */
	val doubted = lab.stamped(
		lab.withRevocationData(
			lab.signed(first, stamper, age = 5),
			listOf(root, timestampRoot).map { lab.revocationList(it, 1) },
			listOf(lab.ocspResponse(first, issuer, stranger)),
		),
		stamper, age = 1,
	)

	/** A file that holds [document], alone in its directory. */
	fun fileWith(document: ByteArray): File = File(tempdir(), "contract.pdf").apply { writeBytes(document) }

	/** The renewal of the document in [file]. */
	suspend fun renewalOf(file: File): RenewBatchUseCase {
		val kept = tempdir()
		val job = RenewalJob("archive", listOf(literalRenewalGlob(file.absolutePath)), promoteBelowLt = true)
		val configured = AppConfig(
			global = GlobalConfig(
				validation = ValidationConfig(useEuLotl = false),
				timestampServer = TimestampServerConfig(url = tsa.url),
			),
			renewalJobs = mapOf(job.name to job),
		)
		val configuration = mockk<ConfigRepository>()
		coEvery { configuration.getCurrentConfig() } returns configured
		coEvery { configuration.loadConfig() } returns configured.right()
		val repository = lab.archiving(*trusted)
		return RenewBatchUseCase(
			CheckArchivalRenewalUseCase(repository), ExtendDocumentUseCase(repository), configuration,
			FileRenewalLock(File(kept, "renewal.lock").toPath()),
			FileRenewalRunRecordStore(File(kept, "renewal-run.json").toPath()),
		)
	}

	/** What one run made of its only document, and how many timestamps it asked for. */
	suspend fun RenewBatchUseCase.once(): Pair<RenewFileStatus, Int> {
		val before = tsa.requestedDigests.size
		val row = this().shouldNotBeNull().jobs.single().files.single()
		return row to tsa.requestedDigests.size - before
	}

	/** Check that two runs renew the document in [file] with [timestamps] timestamps and then leave it alone. */
	suspend fun checkRenewedOnce(file: File, timestamps: Int) {
		val run = renewalOf(file)
		val (row, asked) = run.once()
		withClue(row) { row.status to asked shouldBe (Status.RENEWED to timestamps) }
		val bytes = file.readBytes()
		run.once().let { (again, more) -> again.status to more } shouldBe (Status.SKIPPED to 0)
		file.readBytes() shouldBe bytes
	}

	test("a signature is archived beside an archived one whose revocation data does not count") {
		takeDown(issuerList)
		val alone = fileWith(doubted)
		renewalOf(alone).once().let { (row, asked) -> row.status to asked } shouldBe (Status.SKIPPED to 0)

		checkRenewedOnce(fileWith(lab.signed(second, document = doubted)), timestamps = 2)
		checkRenewedOnce(fileWith(lab.signed(second, stamper, document = doubted)), timestamps = 1)
	}

	/** An archived document of [first] whose data is sound, under an archive timestamp of another authority. */
	val sealedElsewhere = lab.stamped(
		lab.withRevocationData(
			lab.signed(first, stamper, age = 5), listOf(issuer, root, timestampRoot).map { lab.revocationList(it, 1) },
		),
		sealer, age = 1,
	)

	mapOf(
		"without a timestamp" to (lab.signed(first) to issuerList),
		"with a timestamp" to (lab.signed(first, stamper, age = 5) to issuerList),
		"without a timestamp by the one whose archived signature rests on doubted data" to
			(lab.signed(first, document = doubted) to issuerList),
		"without a timestamp whose authority cannot be checked" to
			(lab.signed(first) to rootList),
		"with a timestamp whose authority cannot be checked" to
			(lab.signed(first, stamper, age = 5) to rootList),
		"with a timestamp by the one whose archived signature rests on doubted data" to
			(lab.signed(first, stamper, document = doubted) to issuerList),
	).forEach { (which, case) ->
		val (document, list) = case
		test("no timestamp is asked for while the data for a signature $which cannot be had") {
			takeDown(list)
			val file = fileWith(document)
			val run = renewalOf(file)

			repeat(2) {
				val (row, asked) = run.once()
				withClue(row) { row.status to asked shouldBe (Status.ERROR to 0) }
				row.message.shouldNotBeNull() shouldContain "The revocation data that the signature of A First needs"
				row.warnings.shouldBeEmpty()
				file.readBytes() shouldBe document
				file.parentFile.list().orEmpty().toList() shouldBe listOf("contract.pdf")
			}

			takeDown()
			checkRenewedOnce(file, timestamps = if (which.startsWith("without")) 2 else 1)
		}
	}

	/** An archived document of [first] whose data is sound, under an archive timestamp of the same authority. */
	val sealedAlike = lab.stamped(
		lab.withRevocationData(
			lab.signed(first, sibling, age = 5), listOf(issuer, root).map { lab.revocationList(it, 2) },
		),
		sibling, age = 1,
	)

	listOf(
		Triple("another authority", sealedElsewhere, lab.listPath(sealingRoot)) to "A First",
		Triple("the authority of its signer", sealedAlike, rootList) to "C Third",
	).forEach { (case, waiting) ->
		val (authority, archived, list) = case
		test("the data for an archive timestamp by $authority has to be had, as a new one seals it") {
			takeDown(list)
			val file = fileWith(lab.signed(third, stamper, document = archived))

			val (row, asked) = renewalOf(file).once()

			withClue(row) { row.status to asked shouldBe (Status.ERROR to 0) }
			row.message.shouldNotBeNull() shouldContain "the signature of $waiting needs"
			takeDown()
			checkRenewedOnce(file, timestamps = 1)
		}
	}
})
