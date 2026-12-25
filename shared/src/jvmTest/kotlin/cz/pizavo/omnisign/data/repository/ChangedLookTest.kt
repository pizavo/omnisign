package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.unpackedBySome
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.SignatureImageTextParameters
import eu.europa.esig.dss.pades.validation.PAdESSignature
import eu.europa.esig.dss.pades.validation.PDFDocumentAnalyzer
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.service.crl.OnlineCRLSource
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDResources
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.common.PDStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationPopup
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationText
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceDictionary
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm
import org.apache.pdfbox.pdmodel.interactive.form.PDSignatureField
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField
import java.io.ByteArrayOutputStream
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that the report of a validation warns of a page that looks different now from when it was signed, however
 * many pages there are, that it does not warn of what people and programs do to a signed document without changing its
 * look, and that no page is drawn to find that out.
 */
class ChangedLookTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }

	val root = pki.root("root")
	val signer = pki.issue("signer", root, addresses = setOf(LoopbackPki.Address.CRL))
	val second = pki.issue("second", root)
	val timestamps =
		pki.issue("timestamps", root, LoopbackPki.Purpose.TIMESTAMPS, addresses = setOf(LoopbackPki.Address.CRL))
	val factory = DssServiceFactory(mockk<CredentialStore>(relaxed = true))
	val operations = DocumentOperations(factory, FileTrustStore(tempdir().toPath()), tempdir())

	/** The look of a field of 100 by 20 points that [adjust] changes and that draws [content]. */
	fun PDDocument.look(content: String, adjust: PDAppearanceStream.() -> Unit = {}) =
		PDAppearanceDictionary().also { looks ->
			looks.setNormalAppearance(PDAppearanceStream(this).apply {
				bBox = PDRectangle(100f, 20f)
				contentStream.createOutputStream().use { it.write(content.encodeToByteArray()) }
				adjust()
			})
		}

	/**
	 * A document of [pages] pages of text, the last of which has the field "Amount", which holds 100 and shows a gray
	 * box, the empty field "Note", and the empty signature field "Later".
	 */
	fun unsigned(pages: Int = 3, adjust: PDDocument.() -> Unit = {}): ByteArray = PDDocument().use { document ->
		val fonts = PDResources().apply { put(COSName.getPDFName("F"), PDType1Font(FontName.HELVETICA)) }
		repeat(pages) { number ->
			val text = "BT /F 12 Tf 50 700 Td (Page $number) Tj ET"
			document.addPage(PDPage().apply {
				resources = fonts
				setContents(PDStream(document).apply {
					createOutputStream().use { it.write(text.encodeToByteArray()) }
				})
			})
		}
		val form = PDAcroForm(document).also { document.documentCatalog.acroForm = it }
		val amount = PDTextField(form).apply {
			partialName = "Amount"
			widgets.single().rectangle = PDRectangle(50f, 400f, 100f, 20f)
			widgets.single().appearance = document.look("0.2 g 0 0 100 20 re f")
			cosObject.setString(COSName.V, "100")
		}
		val note = PDTextField(form).apply {
			partialName = "Note"
			widgets.single().rectangle = PDRectangle(50f, 350f, 100f, 20f)
			widgets.single().appearance = document.look("/Tx BMC EMC")
		}
		val later = PDSignatureField(form).apply {
			partialName = "Later"
			widgets.single().rectangle = PDRectangle(50f, 300f, 100f, 40f)
			widgets.single().appearance = document.look("")
		}
		form.fields = listOf(amount, note, later)
		document.getPage(pages - 1).annotations = form.fields.flatMap { it.widgets }
		document.adjust()
		ByteArrayOutputStream().also { document.save(it) }.toByteArray()
	}

	/** The field of this document with [name]. */
	fun PDDocument.field(name: String): PDAnnotation =
		pages.flatMap { it.annotations }.first { it.cosObject.getString(COSName.T) == name }

	/** The field "Amount" of this document. */
	fun PDDocument.amount(): PDAnnotation = field("Amount")

	/** This document with what [change] does to it in a revision of its own, to what it returns. */
	fun ByteArray.changed(change: PDDocument.() -> List<COSDictionary>): ByteArray =
		Loader.loadPDF(this).use { document ->
			document.change().forEach { it.isNeedToBeUpdated = true }
			ByteArrayOutputStream().also { document.saveIncremental(it) }.toByteArray()
		}

	/** This document with the field "Amount" painted in [gray], as when somebody filled it in. */
	fun ByteArray.repainted(gray: String = "0.9") = changed {
		val field = amount()
		field.appearance = look("$gray g 0 0 100 20 re f")
		listOf(field.cosObject)
	}

	/** This document with [value] in the field with [name], which shows what it did before. */
	fun ByteArray.filled(name: String, value: String) = changed {
		listOf(field(name).cosObject.apply { setString(COSName.V, value) })
	}

	/** The warnings of each signature in this report, the oldest first. */
	fun OperationResult<ValidationReport>.allWarnings(): List<List<String>> =
		shouldBeRight().signatures.map { signature -> signature.warnings.map { it.english() } }

	/** Those of [allWarnings] that tell of pages that look different. */
	fun OperationResult<ValidationReport>.warnings(): List<List<String>> =
		allWarnings().map { warnings -> warnings.filter { "Visual difference" in it } }

	/** The warning that names the page with [number]. */
	fun warning(number: Int) = listOf("Visual difference is detected on page(s) [$number]")

	/** For each signature in [document], the pages that the services of [pdf] find to look different. */
	fun differences(
		document: ByteArray,
		pdf: PdfBoxNativeObjectFactory = PdfBoxNativeObjectFactory(),
	): List<List<Int>> {
		val file = InMemoryDocument(document)
		val signatures = PDFDocumentAnalyzer(file).apply { setPdfObjFactory(pdf) }.signatures
		pdf.newPAdESSignatureService().analyzePdfModifications(file, signatures, null)
		return signatures.map { signature ->
			(signature as PAdESSignature).pdfRevision.modificationDetection.visualDifferences.map { it.page }
		}
	}

	/** Sign [document] as [member], with a look that says so in a field that [place] sets. */
	fun signedVisibly(document: ByteArray, member: LoopbackPki.Member, place: PAdESSignatureParameters.() -> Unit) =
		pki.signedPdf(member, document = document) {
			imageParameters.textParameters = SignatureImageTextParameters().apply { text = "Signed" }
			place()
		}

	test("a changed look is a warning of the signature it came after, in documents of ten pages and of more") {
		listOf(1, 10, 11, 12).forEach { pages ->
			withClue(pages) {
				val signed = pki.signedPdf(signer, document = unsigned(pages))

				operations.validate(signed).warnings() shouldBe listOf(emptyList())
				operations.validate(signed.repainted()).warnings() shouldBe listOf(warning(pages))
				differences(signed.repainted()) shouldBe listOf(if (pages > 10) emptyList() else listOf(pages))
			}
		}
	}

	test("another value in a field that still shows the old one is a warning of the signature it came after") {
		val signed = pki.signedPdf(signer, document = unsigned())

		listOf("Amount", "Note").forEach { name ->
			withClue(name) {
				val filled = signed.filled(name, "900")

				operations.validate(filled).warnings() shouldBe listOf(warning(3))
				operations.validate(pki.signedPdf(second, document = filled)).warnings() shouldBe
					listOf(warning(3), emptyList())
				differences(filled) shouldBe listOf(emptyList())
			}
		}
	}

	test("an empty field that gets a look only some programs can unpack is a changed look") {
		val drawing = "0 0 0 rg 0 0 100 40 re f"
		val changed = pki.signedPdf(signer, document = unsigned()).changed {
			val field = field("Later")
			field.appearance = look("") {
				cosObject.setItem(COSName.FILTER, COSName.FLATE_DECODE)
				cosObject.createRawOutputStream().use { it.write(unpackedBySome(drawing)) }
			}
			val shown = field.normalAppearanceStream.cosObject
			shown.createInputStream().use { it.readBytes().decodeToString() } shouldBe drawing
			listOf(field.cosObject)
		}

		operations.validate(changed).warnings() shouldBe listOf(warning(3))
	}

	test("a field that is filled in, with a look that shows it, gives one warning") {
		val signed = pki.signedPdf(signer, document = unsigned())
		val before = operations.validate(signed).allWarnings().single()

		operations.validate(signed.filled("Amount", "900").repainted()).allWarnings().single() - before.toSet() shouldBe
			warning(3)
	}

	test("a form that asks for new looks of its fields after signing is told of by DSS") {
		val asking = pki.signedPdf(signer, document = unsigned()).changed {
			listOf(documentCatalog.getAcroForm(null).cosObject.apply { setBoolean(COSName.NEED_APPEARANCES, true) })
		}
		val warnings = operations.validate(asking).allWarnings().single()

		warnings.filter { "undefined object modifications" in it } shouldHaveSize 1
		warnings.filter { "Visual difference" in it }.shouldBeEmpty()
	}

	test("each signature is compared with the state of the document it was made on") {
		val changed = pki.signedPdf(signer, document = unsigned()).repainted()
		val signedAgain = pki.signedPdf(second, document = changed)

		operations.validate(signedAgain).warnings() shouldBe listOf(warning(3), emptyList())
		operations.validate(signedAgain.repainted("0.5")).warnings() shouldBe listOf(warning(3), warning(3))
	}

	test("what is added to a signed document without changing its look gives no warning") {
		val verifier = CommonCertificateVerifier().apply {
			crlSource = OnlineCRLSource()
			setTrustedCertSources(CommonTrustedCertificateSource().apply { addCertificate(root.token) })
		}

		listOf(3, 12).forEach { pages ->
			val document = unsigned(pages)
			val signed = pki.signedPdf(signer, document = document)
			val archived = pki.signedPdf(
				signer, document = document, timestamps = timestamps, level = SignatureLevel.PAdES_BASELINE_LTA,
				verifier = verifier,
			)
			mapOf(
				"a second signature that shows" to signedVisibly(signed, second) {
					imageParameters.fieldParameters.apply {
						page = pages
						originX = 200f
						originY = 200f
						width = 120f
						height = 40f
					}
				},
				"a signature in the empty field" to
					signedVisibly(signed, second) { imageParameters.fieldParameters.fieldId = "Later" },
				"revocation data and a timestamp of the document" to archived,
				"a comment" to signed.changed {
					val page = getPage(pages - 1)
					val note = PDAnnotationText().apply {
						rectangle = PDRectangle(400f, 700f, 20f, 20f)
						contents = "Agreed"
						popup = PDAnnotationPopup().apply { rectangle = PDRectangle(420f, 600f, 150f, 100f) }
					}
					page.annotations = page.annotations + note + note.popup
					listOf(page.cosObject)
				},
			).forEach { (what, later) ->
				withClue("$what, $pages pages") {
					operations.validate(later).warnings().flatten().shouldBeEmpty()
					differences(later).flatten().shouldBeEmpty()
				}
			}
			operations.validate(archived).shouldBeRight().timestamps shouldHaveSize 1
		}
	}

	test("a field whose look draws another of its resources, which it had before too, is a changed look") {
		val signed = pki.signedPdf(signer, document = unsigned {
			val (dark, light) = listOf("0.2", "0.9").map { gray ->
				PDFormXObject(this).apply {
					bBox = PDRectangle(40f, 20f)
					contentStream.createOutputStream().use { it.write("$gray g 0 0 40 20 re f".encodeToByteArray()) }
				}
			}
			amount().appearance = look("/Fm2 Do") {
				resources = PDResources().apply {
					listOf(dark, light, dark).forEachIndexed { index, form ->
						put(COSName.getPDFName("Fm$index"), form)
					}
				}
			}
		})
		val repointed = signed.changed {
			val look = amount().normalAppearanceStream
			val forms = look.resources.cosObject.getCOSDictionary(COSName.XOBJECT)
			forms.setItem("Fm2", forms.getItem("Fm1"))
			listOf(forms, look.resources.cosObject, look.cosObject)
		}

		operations.validate(signed).warnings() shouldBe listOf(emptyList())
		operations.validate(repointed).warnings() shouldBe listOf(warning(3))
	}

	test("a look that no longer finds its resource, as that was given another name, is a changed look") {
		val (named, renamed) =
			listOf(byteArrayOf(0xE9.toByte()), "\u00e9".encodeToByteArray()).map(COSName::getPDFName)
		val signed = pki.signedPdf(signer, document = unsigned {
			val form = PDFormXObject(this).apply {
				bBox = PDRectangle(100f, 20f)
				contentStream.createOutputStream().use { it.write("0.2 g 0 0 100 20 re f".encodeToByteArray()) }
			}
			amount().appearance = look("/#E9 Do") { resources = PDResources().apply { put(named, form) } }
		})
		val changed = signed.changed {
			val look = amount().normalAppearanceStream
			val forms = look.resources.cosObject.getCOSDictionary(COSName.XOBJECT)
			forms.setItem(renamed, forms.getItem(named))
			forms.removeItem(named)
			listOf(forms, look.resources.cosObject, look.cosObject)
		}

		named.name shouldBe renamed.name
		operations.validate(signed).warnings() shouldBe listOf(emptyList())
		operations.validate(changed).warnings() shouldBe listOf(warning(3))
	}

	test("a field with another picture is a changed look even where PDFBox cannot decode the picture") {
		listOf(COSName.JPX_DECODE, COSName.JBIG2_DECODE).forEach { filter ->
			withClue(filter.name) {
				/** A picture whose packed data is [data], which is of no use to a decoder. */
				fun PDDocument.picture(data: String) = document.createCOSStream().apply {
					createRawOutputStream().use { it.write(data.encodeToByteArray()) }
					setItem(COSName.TYPE, COSName.XOBJECT)
					setItem(COSName.SUBTYPE, COSName.IMAGE)
					setItem(COSName.FILTER, filter)
					listOf(COSName.WIDTH, COSName.HEIGHT, COSName.BITS_PER_COMPONENT).forEach { setInt(it, 8) }
					setItem(COSName.COLORSPACE, COSName.DEVICEGRAY)
				}
				val signed = pki.signedPdf(signer, document = unsigned {
					amount().appearance = look("q 100 0 0 20 0 0 cm /X Do Q") {
						resources = PDResources().also { named ->
							named.put(COSName.getPDFName("X"), PDImageXObject(PDStream(picture("100 EUR")), null))
						}
					}
				})
				val replaced = signed.changed {
					val pictures = amount().normalAppearanceStream.resources.cosObject.getCOSDictionary(COSName.XOBJECT)
					pictures.setItem("X", picture("900 EUR"))
					listOf(pictures, amount().normalAppearanceStream.cosObject)
				}

				operations.validate(signed).warnings() shouldBe listOf(emptyList())
				operations.validate(replaced).warnings() shouldBe listOf(warning(3))
				differences(replaced) shouldBe listOf(emptyList())
			}
		}
	}

	test("a page that takes much memory and time to draw is compared without being drawn") {
		val signed = pki.signedPdf(signer, document = unsigned {
			/** A layer as large as the page that has to be kept while [inner], drawn on it twice, is worked out. */
			fun layer(inner: PDFormXObject?) = PDFormXObject(this).apply {
				bBox = PDRectangle.LETTER
				cosObject.setItem(COSName.GROUP, COSDictionary().apply { setItem(COSName.S, COSName.TRANSPARENCY) })
				if (inner != null) resources = PDResources().apply { put(COSName.getPDFName("Fm"), inner) }
				val content = if (inner == null) "0 0 9 9 re f" else "/Fm Do /Fm Do"
				contentStream.createOutputStream().use { it.write(content.encodeToByteArray()) }
			}
			val layers = generateSequence(layer(null)) { layer(it) }.elementAt(16)
			getPage(2).apply {
				resources = PDResources().apply { put(COSName.getPDFName("Fm"), layers) }
				setContents(PDStream(this@unsigned).apply {
					createOutputStream().use { it.write("/Fm Do".encodeToByteArray()) }
				})
			}
		})
		var warnings: List<List<String>>? = null

		thread(isDaemon = true) { warnings = runBlocking { operations.validate(signed.repainted()).warnings() } }
			.join(20.seconds.inWholeMilliseconds)

		warnings.shouldNotBeNull() shouldBe listOf(warning(3))
	}

	test("the PDF services of the other operations compare no pages") {
		val changed = pki.signedPdf(signer, document = unsigned()).repainted()

		differences(changed) shouldContainExactly listOf(listOf(3))
		differences(changed, factory.buildPdfObjectFactory()) shouldContainExactly listOf(emptyList())
	}
})
