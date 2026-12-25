package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.unpackedBySome
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel as Level
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.e2e.LocalTestTsa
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
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNumber
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.cos.COSString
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
	val tsa = LocalTestTsa.start(timestamps.p12(), LoopbackPki.PASSWORD)
	afterSpec { tsa.close() }
	val trusted = FileTrustStore(tempdir().toPath())
	beforeSpec {
		trusted.add(TrustScope.Global, root.certificate.encoded, TrustedCertificateType.ANY).shouldBeRight()
	}
	val operations = DocumentOperations(factory, trusted, tempdir(), tsa.url)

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

	/** The warning that names [pages]. */
	fun warning(vararg pages: Int) = listOf("Visual difference is detected on page(s) ${pages.toList()}")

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

	/** A font that is called [base], as in the resources of a form. */
	fun font(base: String, vararg entries: Pair<COSName, COSBase>) = COSDictionary().apply {
		setItem(COSName.TYPE, COSName.FONT)
		setItem(COSName.SUBTYPE, COSName.TYPE1)
		setName(COSName.BASE_FONT, base)
		entries.forEach { (key, value) -> setItem(key, value) }
	}

	/** The form of this document. */
	fun PDDocument.form(): COSDictionary = documentCatalog.cosObject.getCOSDictionary(COSName.ACRO_FORM)

	/** The entry [key] of this dictionary, a dictionary that is new if there is none. */
	fun COSDictionary.under(key: COSName): COSDictionary =
		getCOSDictionary(key) ?: COSDictionary().also { setItem(key, it) }

	/**
	 * The document [unsigned] makes, where the form has fonts and a style, the field "Amount" has a style of its own,
	 * room for ten characters, and is printed, and a comment on the last page speaks of 100 EUR.
	 */
	fun withStyles(): ByteArray = unsigned {
		form().setString(COSName.DA, "/Body 10 Tf 0 g")
		form().setBoolean(COSName.NEED_APPEARANCES, true)
		form().under(COSName.DR).under(COSName.FONT).run {
			setItem(COSName.HELV, font("Helvetica"))
			setItem("Body", font("Courier"))
		}
		amount().cosObject.run {
			setString(COSName.DA, "/Body 12 Tf 0 g")
			setInt(COSName.MAX_LEN, 10)
			setInt(COSName.F, 4)
		}
		val page = getPage(2)
		page.annotations = page.annotations + PDAnnotationText().apply {
			rectangle = PDRectangle(400f, 700f, 20f, 20f)
			contents = "100 EUR"
			appearance = look("0.5 g 0 0 100 20 re f")
		}
	}

	test("a change that shows only in some programs, on paper or in the window of a comment is a changed look") {
		val signed = pki.signedPdf(signer, document = withStyles())

		operations.validate(signed).warnings() shouldBe listOf(emptyList())
		mapOf<String, PDDocument.() -> COSDictionary>(
			"white text" to { amount().cosObject.apply { setString(COSName.DA, "/Body 1 Tf 1 g") } },
			"room for one character" to { amount().cosObject.apply { setInt(COSName.MAX_LEN, 1) } },
			"a password" to { amount().cosObject.apply { setInt(COSName.FF, 1 shl 13) } },
			"not on paper" to { amount().cosObject.apply { setInt(COSName.F, 0) } },
			"white text in all fields" to { form().apply { setString(COSName.DA, "/Body 1 Tf 1 g") } },
			"another font" to {
				form().apply { under(COSName.DR).under(COSName.FONT).setItem("Body", font("ZapfDingbats")) }
			},
			"another comment" to { getPage(2).annotations.last().apply { contents = "900 EUR" }.cosObject },
		).forEach { (what, change) ->
			withClue(what) {
				operations.validate(signed.changed { listOf(change()) }).warnings() shouldBe listOf(warning(3))
			}
		}
	}

	test("a change of a file that is not written as a PDF has it is a changed look, however PDFBox reads it") {
		val lastPage: PDDocument.() -> COSDictionary = { getPage(2).cosObject }
		val places = COSName.getPDFName("Dests")

		/** The boxes that the root of the page tree has for all pages. */
		fun PDDocument.boxes(): COSDictionary =
			pages.cosObject.getCOSDictionary(COSName.RESOURCES).getCOSDictionary(COSName.XOBJECT)

		/** A stream with a box that is filled with [gray]. */
		fun PDDocument.box(gray: String): COSStream =
			look("$gray g 0 0 100 20 re f").normalAppearance.appearanceStream.cosObject

		/** The field that lists "Note", which does not say so. */
		fun PDDocument.above(): COSDictionary = (form().getCOSArray(COSName.FIELDS).getObject(1) as COSDictionary)

		/** A link to the place that the document calls "terms". */
		fun link() = COSDictionary().apply {
			setItem(COSName.SUBTYPE, COSName.getPDFName("Link"))
			setItem(COSName.RECT, PDRectangle(50f, 200f, 100f, 20f).cosArray)
			setString(COSName.DEST, "terms")
		}

		/** The entry of the catalog that says that "terms" is the page with [number]. */
		fun PDDocument.terms(number: Int) = COSDictionary().apply {
			val place = COSArray(listOf(getPage(number).cosObject, COSName.getPDFName("Fit")))
			setItem(places, COSDictionary().apply {
				setItem(COSName.NAMES, COSArray(listOf(COSString("terms"), place)))
			})
		}

		val signed = pki.signedPdf(signer, document = unsigned {
			amount().cosObject.setItem(
				COSName.RECT, COSArray(listOf(50L, 400L, 150L, 420L, 0L).map(COSInteger::get)),
			)
			pages.cosObject.setItem(COSName.RESOURCES, COSDictionary().apply {
				setItem(COSName.XOBJECT, COSDictionary().apply { setItem(COSName.NAMES, box("0.2")) })
			})
			pages.cosObject.removeItem(COSName.TYPE)
			lastPage().removeItem(COSName.RESOURCES)
			getPage(2).setContents(PDStream(this).apply {
				createOutputStream().use { it.write("/Names Do".encodeToByteArray()) }
			})
			val note = field("Note").cosObject
			form().getCOSArray(COSName.FIELDS).set(1, COSDictionary().apply {
				setString(COSName.V, "100")
				setItem(COSName.KIDS, COSArray(listOf(note)))
			})
			lastPage().getCOSArray(COSName.ANNOTS).add(link())
			documentCatalog.cosObject.setItem(COSName.NAMES, terms(0))
		})

		operations.validate(signed).warnings() shouldBe listOf(emptyList())
		mapOf<String, PDDocument.() -> COSDictionary>(
			"a field whose place has five numbers" to
				{ amount().apply { appearance = look("0.9 g 0 0 100 20 re f") }.cosObject },
			"a place with an exponent" to {
				field("Later").cosObject.apply {
					setItem(COSName.RECT, COSArray(listOf("5e1", "300", "150", "340").map { COSNumber.get(it) }))
				}
			},
			"the value of a field that only lists its annotation" to { above().apply { setString(COSName.V, "900") } },
			"where a link leads by the name of a place" to
				{ documentCatalog.cosObject.apply { setItem(COSName.NAMES, terms(1)) } },
		).forEach { (what, change) ->
			withClue(what) {
				operations.validate(signed.changed { listOf(change()) }).warnings() shouldBe listOf(warning(3))
			}
		}
		withClue("a box of a part of the page tree without a type, which all pages can take") {
			val changed = signed.changed {
				boxes().setItem(COSName.NAMES, box("0.9"))
				listOf(pages.cosObject)
			}
			operations.validate(changed).warnings() shouldBe listOf(warning(1, 2, 3))
		}
	}

	test("another look for the mouse or for a state that a field is not in is a changed look, and a signature is not") {
		/** A look that is filled with [gray]. */
		fun PDDocument.filledWith(gray: String): PDAppearanceStream =
			look("$gray g 0 0 100 20 re f").normalAppearance.appearanceStream

		val signed = pki.signedPdf(signer, document = unsigned {
			amount().appearance = look("0.2 g 0 0 100 20 re f").apply {
				setRolloverAppearance(filledWith("0.3"))
				setDownAppearance(filledWith("0.4"))
			}
			field("Note").cosObject.setName(COSName.AS, "Off")
			field("Note").appearance.cosObject.setItem(COSName.N, COSDictionary().apply {
				setItem("Yes", filledWith("0.3"))
				setItem("Off", filledWith("0.8"))
			})
			field("Later").appearance = look("").apply {
				setRolloverAppearance(look("/Tx BMC EMC").normalAppearance.appearanceStream)
				setDownAppearance(look("q Q").normalAppearance.appearanceStream)
			}
		})

		operations.validate(signed).warnings() shouldBe listOf(emptyList())
		mapOf<String, PDDocument.() -> COSDictionary>(
			"under the mouse" to { amount().appearance.apply { setRolloverAppearance(filledWith("0.9")) }.cosObject },
			"pressed" to { amount().appearance.apply { setDownAppearance(filledWith("0.9")) }.cosObject },
			"another state" to {
				field("Note").appearance.cosObject.getCOSDictionary(COSName.N)
					.apply { setItem("Yes", filledWith("0.9")) }
			},
			"new under the mouse" to {
				field("Note").appearance.apply { setRolloverAppearance(filledWith("0.9")) }.cosObject
			},
		).forEach { (what, change) ->
			withClue(what) {
				val changed = signed.changed { listOf(change(), amount().cosObject, field("Note").cosObject) }
				operations.validate(changed).warnings() shouldBe listOf(warning(3))
			}
		}
		val both = pki.signedPdf(second, document = signed) { imageParameters.fieldParameters.fieldId = "Later" }
		operations.validate(both).warnings() shouldBe listOf(emptyList(), emptyList())
	}

	test("what Acrobat changes besides when somebody signs gives no warning") {
		val usual = COSDictionary().apply {
			val quote = COSName.getPDFName("quotesingle")
			setItem(COSName.DIFFERENCES, COSArray(listOf(COSInteger.get(39), quote)))
		}

		listOf(unsigned(), withStyles()).forEachIndexed { index, document ->
			val signed = pki.signedPdf(signer, document = document)
			val prepared = signed.changed {
				val form = form()
				if (!form.containsKey(COSName.DA)) form.setString(COSName.DA, "/Helv 0 Tf 0 g ")
				form.removeItem(COSName.NEED_APPEARANCES)
				form.setInt(COSName.SIG_FLAGS, 3)
				form.under(COSName.DR).under(COSName.FONT).run {
					setItem(COSName.HELV, font("Helvetica", COSName.NAME to COSName.HELV, COSName.ENCODING to usual))
					setItem(COSName.ZA_DB, font("ZapfDingbats", COSName.NAME to COSName.ZA_DB))
					setItem("T1_0", font("Mine"))
				}
				val field = PDSignatureField(documentCatalog.getAcroForm(null)).apply {
					partialName = "Buyer"
					widgets.single().rectangle = PDRectangle(50f, 100f, 100f, 40f)
					cosObject.setString(COSName.DA, "/T1_0 0 Tf 0 g")
				}
				form.getCOSArray(COSName.FIELDS).add(field.cosObject)
				val page = getPage(2)
				page.annotations.forEach { it.setModifiedDate("D:20260101120000Z") }
				listOf("Amount", "Note").forEach { name ->
					field(name).cosObject.run { setInt(COSName.FF, getInt(COSName.FF, 0) or 1) }
				}
				page.annotations = page.annotations + field.widgets
				page.annotations.map { it.cosObject } + form + page.cosObject
			}
			val both = pki.signedPdf(second, document = prepared) {
				imageParameters.fieldParameters.fieldId = "Buyer"
			}

			withClue(index) {
				operations.validate(both).warnings() shouldBe listOf(emptyList(), emptyList())
			}
		}
	}

	test("a document that OmniSign signs again, timestamps or extends gives no warning") {
		val signed = pki.signedPdf(signer, document = withStyles(), timestamps = timestamps)
		val look = VisibleSignatureParameters(page = 3, x = 200f, y = 200f, width = 120f, height = 40f, text = "Signed")

		mapOf(
			"signed again" to operations.sign(signer, signed),
			"signed again with a look" to operations.sign(signer, signed, look = look),
			"signed again with an archive timestamp" to operations.sign(signer, signed, Level.PADES_BASELINE_LTA),
		).mapValues { it.value.shouldBeRight().outputBytes }
			.plus("extended" to operations.extend(signed).shouldBeRight().outputBytes)
			.forEach { (what, later) ->
				withClue(what) { operations.validate(later).warnings().flatten().shouldBeEmpty() }
			}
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

	test("a reply that lies where its comment does gives no warning, unless it shows something there") {
		/** A comment with [words] and its window, both always in the same place. */
		fun comment(words: String): List<PDAnnotation> {
			val window = PDAnnotationPopup().apply { rectangle = PDRectangle(420f, 600f, 150f, 100f) }
			val comment = PDAnnotationText().apply {
				rectangle = PDRectangle(400f, 700f, 20f, 20f)
				contents = words
				popup = window
			}
			return listOf(comment, window)
		}
		val signed = pki.signedPdf(signer, document = unsigned { getPage(0).annotations = comment("100 EUR") })

		/** The signed document with a reply to its comment. */
		fun replied(isHidden: Boolean) = signed.changed {
			val page = getPage(0)
			val reply = comment("Agreed")
			(reply.first() as PDAnnotationText).inReplyTo = page.annotations.first { it is PDAnnotationText }
			reply.first().isHidden = isHidden
			page.annotations = page.annotations + reply
			listOf(page.cosObject)
		}

		operations.validate(replied(isHidden = true)).warnings().flatten().shouldBeEmpty()
		operations.validate(replied(isHidden = false)).warnings() shouldContainExactly listOf(warning(1))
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
