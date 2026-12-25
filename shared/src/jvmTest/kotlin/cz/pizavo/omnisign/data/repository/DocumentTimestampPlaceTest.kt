package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import eu.europa.esig.dss.enumerations.CertificationPermission
import eu.europa.esig.dss.pades.SignatureImageParameters
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that a document timestamp puts its field on the page of the earliest signature when the first page has no
 * annotations, so that a document certified with no changes allowed is not reported as changed after its extension,
 * and on the first page otherwise, as before.
 */
class DocumentTimestampPlaceTest : FunSpec({

	timeout = 5.minutes.inWholeMilliseconds

	val directory = tempdir()
	val set = LoopbackSigning(directory)
	val lab = RevocationLab { File(directory, "trust-${System.nanoTime()}").apply { mkdirs() } }
	afterSpec {
		set.close()
		lab.close()
	}
	val authority = set.authority("OmniSign Test Authority").also { set.publish("/authority.crl", it) }
	val signer = set.signer("OmniSign Test Signer", crl = "/authority.crl", authority = authority, keySize = 2048)
	val config = ResolvedConfig.resolve(set.global(), null, null).shouldBeRight()

	/** A document of three pages, the first of which has a link when it is [linking]. */
	fun document(linking: Boolean = false): ByteArray = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			repeat(3) { document.addPage(PDPage()) }
			if (linking) document.getPage(0).annotations = listOf(PDAnnotationLink())
			document.save(out)
		}
	}.toByteArray()

	/** [document] signed with a signature that shows on the page [number] and certifies it with [permission]. */
	fun signedOn(number: Int, permission: CertificationPermission? = null, document: ByteArray = document()) =
		lab.signed(signer, document = document) {
			this.permission = permission
			imageParameters = SignatureImageParameters().apply {
				textParameters.text = "Signed"
				fieldParameters.apply {
					page = number
					originX = 50f
					originY = 50f
					width = 100f
					height = 40f
				}
			}
		}

	/** [document] extended to [level]. */
	suspend fun extended(document: ByteArray, level: SignatureLevel): ByteArray =
		set.archiving(set.trusting(authority.certificate, set.timestampCa))
			.extendDocument(ArchivingParameters(document, "contract.pdf", level, config))
			.shouldBeRight().also { it.achievedLevel shouldBe level }.outputBytes

	/** The numbers of the pages that show the document timestamps of [document], in the order they were made. */
	fun timestampPages(document: ByteArray): List<Int> = Loader.loadPDF(document).use { opened ->
		opened.pages.flatMapIndexed { index, page ->
			page.annotations.mapNotNull { it.cosObject.getCOSDictionary(COSName.V) }
				.filter { it.getNameAsString(COSName.TYPE) == "DocTimeStamp" }
				.map { it.getCOSArray(COSName.BYTERANGE).getInt(2) to index + 1 }
		}.sortedBy { (end, _) -> end }.map { (_, page) -> page }
	}

	/** Whether the first page of [document] has a list of annotations. */
	fun annotatesFirstPage(document: ByteArray): Boolean =
		Loader.loadPDF(document).use { it.getPage(0).cosObject.containsKey(COSName.ANNOTS) }

	/** Check that the report on [document] says of no signature that anything forbidden was changed after it. */
	suspend fun shouldCountAsUnchanged(document: ByteArray) {
		val report = lab.validate(
			document, authority to TrustedCertificateType.CA, set.timestampAuthority to TrustedCertificateType.CA,
			services = set.factory,
		)
		report.signatures shouldHaveSize 1
		report.signatures.flatMap { it.errors + it.warnings }.map { it.english() }
			.filter { "changes" in it }.shouldBeEmpty()
	}

	listOf(
		SignatureLevel.PADES_BASELINE_T to listOf(2),
		SignatureLevel.PADES_BASELINE_LT to listOf(2),
		SignatureLevel.PADES_BASELINE_LTA to listOf(2, 2),
	).forEach { (level, pages) ->
		test("extending a certified document to ${level.name} changes nothing that its certification forbids") {
			val certified = signedOn(2, CertificationPermission.NO_CHANGE_PERMITTED)

			val extended = extended(certified, level)

			timestampPages(extended) shouldBe pages
			annotatesFirstPage(extended) shouldBe false
			shouldCountAsUnchanged(extended)
		}
	}

	test("renewing such a document puts the next timestamp on the same page") {
		val archived =
			extended(signedOn(2, CertificationPermission.NO_CHANGE_PERMITTED), SignatureLevel.PADES_BASELINE_LTA)

		val renewed = extended(archived, SignatureLevel.PADES_BASELINE_LTA)

		timestampPages(renewed) shouldBe listOf(2, 2, 2)
		annotatesFirstPage(renewed) shouldBe false
		shouldCountAsUnchanged(renewed)
	}

	test("signing at B-LTA puts the timestamp on the page of the new signature") {
		val parameters = set.parameters(signer, SignatureLevel.PADES_BASELINE_LTA, document()).copy(
			visibleSignature = VisibleSignatureParameters(
				page = 3, x = 50f, y = 50f, width = 100f, height = 40f, text = "Signed",
			),
		)

		val signed = set.signing(signer, set.trusting(authority.certificate, set.timestampCa))
			.signDocument(parameters).shouldBeRight()

		signed.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA.name
		timestampPages(signed.outputBytes) shouldBe listOf(3)
		annotatesFirstPage(signed.outputBytes) shouldBe false
	}

	test("a first page with annotations gets the timestamps, as before") {
		val linked = signedOn(2, document = document(linking = true))
		val invisible = lab.signed(signer, document = document())

		timestampPages(extended(linked, SignatureLevel.PADES_BASELINE_LTA)) shouldBe listOf(1, 1)
		timestampPages(extended(invisible, SignatureLevel.PADES_BASELINE_LTA)) shouldBe listOf(1, 1)
	}
})
