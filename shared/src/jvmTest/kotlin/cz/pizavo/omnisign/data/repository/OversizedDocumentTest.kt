package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.HandwrittenPdf
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.e2e.LocalTestTsa
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdfwriter.compress.CompressParameters
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDResources
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.common.PDStream
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceDictionary
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.DeflaterOutputStream
import javax.imageio.ImageIO

/**
 * Verifies that a small document that would take up more memory than one may is refused by every operation, with an
 * error that says so, wherever the reason is: in compressed data among the certificates, in a stream that holds the
 * objects of the document or in its cross-reference table, in the number of its objects or of the entries of the table,
 * or only in the state it was signed in. The same document with less of it is accepted, and so is one whose pictures
 * would unpack to that much, as no operation needs them.
 */
class OversizedDocumentTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }

	val root = pki.root("root")
	val revocation = setOf(LoopbackPki.Address.CRL)
	val signer = pki.issue("signer", root, addresses = revocation)
	val timestamps = pki.issue("timestamps", root, LoopbackPki.Purpose.TIMESTAMPS, addresses = revocation)
	val trusted = FileTrustStore(tempdir().toPath())
	beforeSpec {
		trusted.add(TrustScope.Global, root.certificate.encoded, TrustedCertificateType.ANY).shouldBeRight()
	}
	val tsa = LocalTestTsa.start(timestamps.p12(), LoopbackPki.PASSWORD)
	afterSpec { tsa.close() }
	val directory = tempdir()
	val operations = DocumentOperations(
		DssServiceFactory(mockk<CredentialStore>(relaxed = true)), trusted, directory,
		timestampServer = tsa.url,
	)

	/** A PDF of one page to whose catalog [fill] adds, whose objects are in a compressed stream when [packed]. */
	fun pdf(packed: Boolean, fill: (PDDocument) -> Unit): ByteArray = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			fill(document)
			document.save(
				out, if (packed) CompressParameters.DEFAULT_COMPRESSION else CompressParameters.NO_COMPRESSION,
			)
		}
	}.toByteArray()

	/** A PDF among whose certificates is a stream that unpacks to [size] bytes of nothing. */
	fun withCertificate(size: Int): ByteArray = pdf(packed = false) { document ->
		val certificate = document.document.createCOSStream()
		certificate.createOutputStream(COSName.FLATE_DECODE).use { it.write(ByteArray(size)) }
		val store = COSDictionary().apply { setItem("Certs", COSArray().apply { add(certificate) }) }
		document.documentCatalog.cosObject.setItem("DSS", store)
	}

	/** A PDF whose stream of objects unpacks to [size] bytes and a few more. */
	fun withObjects(size: Int): ByteArray = pdf(packed = true) { document ->
		val text = COSDictionary().apply { setItem("Text", COSString("a".repeat(size).encodeToByteArray())) }
		document.getPage(0).cosObject.setItem("Extra", text)
	}

	/** A PDF whose cross-reference table is a stream that unpacks to [size] bytes more than the table needs. */
	fun withReferences(size: Int): ByteArray {
		val out = ByteArrayOutputStream()
		val offsets = mutableListOf(0)

		/** Write [content] as the object with the next number. */
		fun add(content: ByteArray) {
			offsets += out.size()
			out.write("${offsets.lastIndex} 0 obj\n".encodeToByteArray() + content + "\nendobj\n".encodeToByteArray())
		}

		out.write("%PDF-1.7\n".encodeToByteArray())
		add("<</Type/Catalog/Pages 2 0 R>>".encodeToByteArray())
		add("<</Type/Pages/Count 1/Kids[3 0 R]>>".encodeToByteArray())
		add("<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]>>".encodeToByteArray())
		val start = out.size()
		val rows = (offsets + start).flatMapIndexed { number, offset ->
			listOf(if (number == 0) 0 else 1, offset shr 8, offset and 0xff, 0).map { it.toByte() }
		}
		val table = ByteArrayOutputStream().also { packed ->
			DeflaterOutputStream(packed).use { it.write(rows.toByteArray() + ByteArray(size)) }
		}.toByteArray()
		val entries = "/Type/XRef/Size 5/W[1 2 1]/Root 1 0 R/Filter/FlateDecode/Length ${table.size}"
		add("<<$entries>>stream\n".encodeToByteArray() + table + "\nendstream".encodeToByteArray())
		out.write("startxref\n$start\n%%EOF".encodeToByteArray())
		return out.toByteArray()
	}

	/** The objects that hold each other in the file to make [size] / 3 arrays of a few thousand. */
	fun holders(size: Int): IntRange = 101..100 + maxOf(1, size / 3 / ARRAYS)

	/** The text of the [holders] and of what is in them. */
	fun arrays(size: Int): String = HandwrittenPdf.nested(holders(size).count() + 1, "[]".repeat(minOf(size, ARRAYS)))

	/** A PDF with [size] / 3 arrays, from the text of a few of them. */
	fun withArrays(size: Int): ByteArray = HandwrittenPdf(5 to arrays(size)).plain()

	/**
	 * A PDF with [size] / 3 arrays in objects that are missing in its cross-reference table, which has one with a higher
	 * number, so that a signature takes no number of theirs.
	 */
	fun withUnlistedArrays(size: Int): ByteArray {
		val references = holders(size).joinToString(" ") { "$it 0 R" }
		val page = "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]/X[$references]>>"
		return HandwrittenPdf(3 to page, 5 to arrays(size), 1_000_000 to "<<>>").plain(unlisted = holders(size).toSet())
	}

	/** A PDF whose cross-reference table has [size] / 3 entries for objects that are not there. */
	fun withEntries(size: Int): ByteArray = HandwrittenPdf().withEntries(size / 3)

	/** A picture whose [packed] data [filter] unpacks, [side] pixels a side in shades of gray. */
	fun PDDocument.picture(filter: COSName, packed: ByteArray, side: Int = 20) = PDImageXObject(
		PDStream(document.createCOSStream().apply {
			createRawOutputStream().use { it.write(packed) }
			setItem(COSName.FILTER, filter)
			setItem(COSName.TYPE, COSName.XOBJECT)
			setItem(COSName.SUBTYPE, COSName.IMAGE)
			setInt(COSName.WIDTH, side)
			setInt(COSName.HEIGHT, side)
			setInt(COSName.BITS_PER_COMPONENT, 8)
			setItem(COSName.COLORSPACE, COSName.DEVICEGRAY)
		}),
		null,
	)

	/** Too much data, packed into a few kilobytes. */
	val nothing = ByteArrayOutputStream().also { packed ->
		DeflaterOutputStream(packed).use { it.write(ByteArray(TOO_MUCH)) }
	}.toByteArray()

	/** The file of a small picture in [format]. */
	fun pictureFile(format: String): ByteArray = ByteArrayOutputStream().also { out ->
		ImageIO.write(BufferedImage(20, 20, BufferedImage.TYPE_INT_RGB), format, out)
	}.toByteArray()

	/** Resources that name a picture of each kind "X0", "X1" and so on. The first one unpacks to too much. */
	fun PDDocument.pictures() = PDResources().apply {
		listOf(
			picture(COSName.FLATE_DECODE, nothing, side = 1_700),
			picture(COSName.DCT_DECODE, pictureFile("jpeg")),
			picture(COSName.CCITTFAX_DECODE, ByteArray(10)),
			picture(COSName.JPX_DECODE, ByteArray(10)),
			picture(COSName.JBIG2_DECODE, ByteArray(10)),
		).forEachIndexed { index, picture -> put(COSName.getPDFName("X$index"), picture) }
	}

	/** A PDF with [pictures] on its page and others in the look of its field "Seal". */
	fun withPictures(): ByteArray = pdf(packed = true) { document ->
		val drawing = List(5) { "q 100 0 0 20 0 0 cm /X$it Do Q" }.joinToString(" ").encodeToByteArray()
		val form = PDAcroForm(document).also { document.documentCatalog.acroForm = it }
		val seal = PDTextField(form).apply { partialName = "Seal" }
		form.fields = listOf(seal)
		seal.widgets.single().apply {
			rectangle = PDRectangle(50f, 400f, 100f, 20f)
			appearance = PDAppearanceDictionary().also { looks ->
				looks.setNormalAppearance(PDAppearanceStream(document).apply {
					bBox = PDRectangle(100f, 20f)
					resources = document.pictures()
					contentStream.createOutputStream().use { it.write(drawing) }
				})
			}
		}
		document.getPage(0).apply {
			resources = document.pictures()
			setContents(PDStream(document).apply { createOutputStream().use { it.write(drawing) } })
			annotations = seal.widgets
		}
	}

	val kinds = listOf(
		::withCertificate, ::withObjects, ::withReferences, ::withArrays, ::withUnlistedArrays, ::withEntries,
	)

	test("the documents are small and valid: with less data in them, all are accepted") {
		kinds.forEach { document ->
			withClue(document.name) {
				document(TOO_MUCH).size shouldBeLessThan 20_000
				val signed = pki.signedPdf(signer, document = document(1_000))

				operations.validate(document(1_000)).shouldBeRight().signatures shouldHaveSize 0
				operations.validate(signed).shouldBeRight().signatures shouldHaveSize 1
				operations.assessRenewal(signed).shouldBeRight()
				operations.inspect(signed).shouldBeRight().level shouldBe SignatureLevel.PADES_BASELINE_B
				operations.sign(signer, document(1_000), SignatureLevel.PADES_BASELINE_B).shouldBeRight()
			}
		}
	}

	test("a validation refuses a document that unpacks to too much") {
		kinds.forEach { document ->
			withClue(document.name) {
				operations.validate(document(TOO_MUCH)).shouldBeLeft() shouldBe ValidationError.unpacksTooLarge()
			}
		}
	}

	test("a signature refuses a document that unpacks to too much") {
		kinds.forEach { document ->
			withClue(document.name) {
				operations.sign(signer, document(TOO_MUCH), SignatureLevel.PADES_BASELINE_B).shouldBeLeft() shouldBe
					SigningError.unpacksTooLarge()
			}
		}
	}

	test("an extension, the inspection before it and a renewal check refuse a document that unpacks to too much") {
		(kinds - ::withUnlistedArrays).forEach { document ->
			val signed = pki.signedPdf(signer, document = document(TOO_MUCH))
			withClue(document.name) {
				signed.size shouldBeLessThan 80_000
				operations.extend(signed).shouldBeLeft() shouldBe ArchivingError.unpacksTooLarge()
				operations.inspect(signed).shouldBeLeft() shouldBe ArchivingError.unpacksTooLarge()
				operations.assessRenewal(signed).shouldBeLeft() shouldBe ArchivingError.unpacksTooLarge()
			}
		}
	}

	test("the inspection refuses a document before it opens it, also one that cannot be opened") {
		val unreadable = withEntries(TOO_MUCH).toString(Charsets.ISO_8859_1).replace("/Root", "/Boot")
			.toByteArray(Charsets.ISO_8859_1)

		operations.inspect(unreadable).shouldBeLeft() shouldBe ArchivingError.unpacksTooLarge()
	}

	test("a validation refuses a document that takes too much in the state it was signed in only") {
		/** The last state of a document that was signed with [size] / 3 arrays, which the table does not name now. */
		fun signedWith(size: Int): ByteArray {
			val signed = pki.signedPdf(signer, document = withArrays(size))
			return HandwrittenPdf.rewritten(signed, forgotten = setOf(5) + holders(size))
		}

		operations.validate(signedWith(1_000)).shouldBeRight().signatures shouldHaveSize 1
		operations.validate(signedWith(TOO_MUCH)).shouldBeLeft() shouldBe ValidationError.unpacksTooLarge()
	}

	test("pages that a few objects make up count for every signature that is compared with them") {
		/** A document that has 131,072 pages more since the last of its [signatures] was made. */
		fun withManyPages(signatures: Int): ByteArray {
			val signed = (1..signatures).fold(LoopbackPki.unsignedPdf()) { document, _ ->
				pki.signedPdf(signer, document = document)
			}
			return Loader.loadPDF(signed).use { document ->
				val added = (1..17).runningFold(PDPage().cosObject) { part, _ ->
					COSDictionary().apply {
						setItem(COSName.TYPE, COSName.PAGES)
						setItem(COSName.KIDS, COSArray(listOf(part, part)))
					}
				}
				val pages = document.pages.cosObject.apply { getCOSArray(COSName.KIDS).add(added.last()) }
				(added + pages).forEach { it.isNeedToBeUpdated = true }
				ByteArrayOutputStream().also { document.saveIncremental(it) }.toByteArray()
			}
		}

		operations.validate(withManyPages(signatures = 1)).shouldBeRight().signatures.single().subIndication shouldBe
			"FORMAT_FAILURE"
		operations.validate(withManyPages(signatures = 3)).shouldBeLeft() shouldBe ValidationError.unpacksTooLarge()
	}

	test("a document with pictures on its page, in its field and in its signatures passes every operation") {
		val image = File(directory, "seal.png").apply { writeBytes(pictureFile("png")) }.path
		val box = VisibleSignatureParameters(x = 50f, y = 50f, width = 100f, height = 50f, imagePath = image)
		val document = withPictures()

		/** Sign [document] with the picture in the signature's [place]. */
		suspend fun signed(document: ByteArray, place: VisibleSignatureParameters) =
			operations.sign(signer, document, SignatureLevel.PADES_BASELINE_B, place).shouldBeRight().outputBytes

		document.size shouldBeLessThan 20_000
		operations.validate(document).shouldBeRight()
		val signedTwice = signed(signed(document, box), box.copy(y = 150f))
		val stamped = pki.signedPdf(signer, document = signedTwice, timestamps = timestamps)
		operations.inspect(stamped).shouldBeRight()
		operations.assessRenewal(stamped).shouldBeRight()
		val extended = operations.extend(stamped).shouldBeRight().outputBytes

		operations.validate(extended).shouldBeRight().signatures.map { it.indication } shouldBe
			List(3) { ValidationIndication.TOTAL_PASSED }
	}

	test("a picture in a field that is changed after signing is told of like any other changed look") {
		val signed = pki.signedPdf(signer, document = withPictures())

		repeat(5) { index ->
			val changed = Loader.loadPDF(signed).use { document ->
				val look = document.getPage(0).annotations.first().normalAppearanceStream
				val picture = look.resources.getXObject(COSName.getPDFName("X$index")).cosObject
				val packed = picture.createRawInputStream().use { it.readBytes() }
				picture.createRawOutputStream().use { it.write(packed + 1) }
				picture.isNeedToBeUpdated = true
				ByteArrayOutputStream().also { document.saveIncremental(it) }.toByteArray()
			}
			withClue(index) {
				val warnings =
					operations.validate(changed).shouldBeRight().signatures.single().warnings.map { it.english() }
				warnings.filter { "Visual difference" in it } shouldHaveSize 1
				warnings.filter { "undefined object modifications" in it }.shouldBeEmpty()
			}
		}
	}
}) {
	private companion object {
		/** More bytes than the streams of a document of a few kilobytes may unpack to, and three for each array. */
		const val TOO_MUCH = 3 * 1024 * 1024

		/** How many arrays there are in the innermost of the objects that hold each other. */
		const val ARRAYS = 6_000
	}
}
