package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.ObjectsTooLargeException
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.data.pdf.UnpackingLimits
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.model.InMemoryDocument
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.pdmodel.PDPageContentStream
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.time.Clock

/**
 * Verifies that a visible signature that cannot be drawn is refused before a token is opened, with an error that names
 * the option of `sign` at fault and says what it may be.
 */
class VisibleSignatureRefusalTest : FunSpec({

	val directory = tempdir()
	val set = LoopbackSigning(directory)
	afterSpec { set.close() }
	val signer = set.signer("OmniSign Visible Signer", keySize = 2048)
	val box = VisibleSignatureParameters(x = 50f, y = 40f, width = 200f, height = 50f)

	/** A PDF with so many empty [pages] of 400 by 600 units, turned by [rotation] and then changed by [change]. */
	fun document(pages: Int = 1, rotation: Int = 0, change: (PDDocument) -> Unit = {}): ByteArray =
		ByteArrayOutputStream().also { out ->
			PDDocument().use { document ->
				repeat(pages) {
					document.addPage(PDPage(PDRectangle(400f, 600f)).apply { this.rotation = rotation })
				}
				change(document)
				document.save(out)
			}
		}.toByteArray()

	/** Sign [document] as [leaf] with a signature that shows as [look] says. */
	suspend fun sign(look: VisibleSignatureParameters, document: ByteArray = document(), leaf: TestPki.Leaf = signer) =
		set.signing(leaf, set.trusting(set.signerCa)).signDocument(
			set.parameters(leaf, SignatureLevel.PADES_BASELINE_B, document).copy(visibleSignature = look),
		)

	/** The error that [look] on [document] ends with before any token is opened. */
	suspend fun refusal(look: VisibleSignatureParameters, document: ByteArray = document()): OperationError {
		val before = set.tokensOpened.get()
		val error = sign(look, document).shouldBeLeft()
		set.tokensOpened.get() shouldBe before
		return error
	}

	/** The message of the refusal of [look] on [document], which has to be one of invalid parameters. */
	suspend fun message(look: VisibleSignatureParameters, document: ByteArray = document()): String =
		refusal(look, document).shouldBeInstanceOf<SigningError.InvalidParameters>().message

	test("a page the document does not have is refused with the numbers it may have") {
		message(box.copy(page = 7)) shouldBe "--vis-page is 7, but has to be 1, as the document has one page."
		message(box.copy(page = 0)) shouldBe "--vis-page is 0, but has to be 1, as the document has one page."
		message(box.copy(page = 4), document(pages = 3)) shouldBe
			"--vis-page is 4, but has to be from 1 to 3, as the document has 3 pages."
		message(box, document(pages = 0)) shouldBe "The document has no page that could show a visible signature."
	}

	test("a signature lies on the page its number names, and on no other") {
		listOf(1 to listOf(1, 0, 0), 2 to listOf(0, 1, 0), 3 to listOf(0, 0, 1)).forEach { (page, expected) ->
			val signed = sign(box.copy(page = page), document(pages = 3)).shouldBeRight().outputBytes

			Loader.loadPDF(signed).use { pdf -> pdf.pages.map { it.annotations.size } } shouldBe expected
		}
	}

	test("a number that no box can have is refused, whichever of the four it is") {
		message(box.copy(x = -5f)) shouldBe "--vis-x is -5, but has to be a number of 0 or more."
		message(box.copy(y = -0.5f)) shouldBe "--vis-y is -0.5, but has to be a number of 0 or more."
		message(box.copy(width = -200f)) shouldBe "--vis-width is -200, but has to be a number of 0 or more."
		message(box.copy(height = Float.NaN)) shouldBe "--vis-height is NaN, but has to be a number of 0 or more."
		message(box.copy(x = Float.POSITIVE_INFINITY)) shouldBe
			"--vis-x is Infinity, but has to be a number of 0 or more."
		sign(box.copy(x = 0f, y = 0f, width = 0f, height = 0f)).shouldBeRight()
	}

	test("a box that reaches past the page is refused with the size of the page as it is shown") {
		message(box.copy(x = 350.5f)) shouldBe
			"The visible signature reaches past the right edge of page 1, which is 400 units wide: it starts at " +
			"--vis-x 350.5 and is 200 wide. Make --vis-x or --vis-width smaller."
		message(box.copy(y = 580f)) shouldBe "The visible signature reaches past the bottom edge of page 1, which is " +
			"600 units high: it starts at --vis-y 580 and is 50 high. Make --vis-y or --vis-height smaller."
		message(box.copy(y = 380f), document(rotation = 90)) shouldBe "The visible signature reaches past the bottom " +
			"edge of page 1, which is 400 units high: it starts at --vis-y 380 and is 50 high. Make --vis-y or " +
			"--vis-height smaller."
		message(box.copy(x = 450f), document(rotation = 270)) shouldContain
			"right edge of page 1, which is 600 units wide"
		sign(box.copy(x = 200f, y = 550f)).shouldBeRight()
		sign(box.copy(x = 400f, y = 350f), document(rotation = 90)).shouldBeRight()
	}

	test("a box that lies on the page but outside the part that is shown is refused") {
		val cut = document { it.getPage(0).cropBox = PDRectangle(30f, 200f, 300f, 400f) }

		message(box.copy(y = 380f), cut) shouldContain "bottom edge of page 1, which is 400 units high"
		message(box.copy(x = 110f), cut) shouldContain "right edge of page 1, which is 300 units wide"
	}

	test("a box as large as its text is refused when that is too large for the page") {
		message(box.copy(x = 350f, width = 0f, text = "Signed by the faculty")) shouldContain
			"right edge of page 1, which is 400 units wide: it starts at --vis-x 350 and is "
		message(box.copy(x = 350f, width = 0f)) shouldContain "right edge of page 1"
	}

	test("a label that only the signer's name makes too wide for the page is refused once the signer is known") {
		val longNamed = set.signer("OmniSign Visible Signer With A Name That Goes On And On", keySize = 2048)
		val look = box.copy(x = 150f, width = 0f)

		sign(look).shouldBeRight()
		sign(look, leaf = longNamed).shouldBeLeft().shouldBeInstanceOf<SigningError.InvalidParameters>()
			.message shouldContain "right edge of page 1"
	}

	test("a box with no room for its text is refused, and one for an image is not") {
		message(box.copy(width = 5f)) shouldBe
			"--vis-width is 5, which leaves no room for a text. It has to be more than 10, or 0 for a box as large " +
			"as the text."
		message(box.copy(height = 10f, text = "Signed")) shouldBe
			"--vis-height is 10, which leaves no room for a text. It has to be more than 10, or 0 for a box as large " +
			"as the text."
		sign(box.copy(width = 10.5f, height = 10.5f)).shouldBeRight()
		val logo = File(directory, "small.png")
		ImageIO.write(BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB), "png", logo)
		sign(box.copy(width = 5f, height = 5f, imagePath = logo.path)).shouldBeRight()
	}

	test("a box over a link is refused, and one beside it is not") {
		val linked = document { pdf ->
			pdf.getPage(0).annotations.add(PDAnnotationLink().apply { rectangle = PDRectangle(100f, 520f, 50f, 20f) })
		}

		message(box, linked) shouldBe "The visible signature would cover a link, a form field, a note or another " +
			"signature on page 1. Move it with --vis-x and --vis-y, or make it smaller with --vis-width and " +
			"--vis-height."
		sign(box.copy(y = 80f), linked).shouldBeRight()
	}

	test("a text is refused at the first character that no font shows, and a Greek one is shown") {
		message(box.copy(text = "Podpis 签名")) shouldBe
			"--vis-text holds '签' (U+7B7E), which the visible signature cannot show. It shows Latin, Greek and " +
			"Cyrillic letters, digits, common signs and line breaks."
		message(box.copy(text = "Signed\there")) shouldContain "--vis-text holds the character U+0009, which"
		message(box.copy(text = "😀")) shouldContain "--vis-text holds '😀' (U+1F600), which"

		val signed = sign(box.copy(text = "Υπογραφή")).shouldBeRight().outputBytes
		Loader.loadPDF(signed).use { pdf ->
			val drawn = pdf.signatureFields.single().widgets.single().normalAppearanceStream.shouldNotBeNull()
			val page = PDPage().also { pdf.addPage(it) }
			PDPageContentStream(pdf, page).use { it.drawForm(drawn) }
			PDFTextStripper().apply { startPage = pdf.numberOfPages }.getText(pdf).trim() shouldBe "Υπογραφή"
		}
	}

	test("a blank text is no text, whatever it is made of") {
		sign(box.copy(text = " \t ")).shouldBeRight()
	}

	test("an image that cannot be read or is none is refused with its name") {
		val junk = File(directory, "junk.png").apply { writeText("no image") }
		val whole = ByteArrayOutputStream().also {
			ImageIO.write(BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB), "png", it)
		}.toByteArray()
		val damaged = File(directory, "damaged.png").apply { writeBytes(whole.copyOf(40)) }
		val absent = File(directory, "absent.png")

		listOf(junk, damaged).forEach { file ->
			withClue(file.name) {
				message(box.copy(imagePath = file.path)) shouldContain
					"${file.name}', which is not an image that a PDF can show. Use a PNG or JPEG file."
			}
		}
		listOf(absent, directory).forEach { file ->
			withClue(file.name) {
				message(box.copy(imagePath = file.path)) shouldContain "${file.name}', which cannot be read."
			}
		}
	}

	test("a document whose objects take too much memory is refused before it is opened to look at its page") {
		val budget = UnpackingBudget(UnpackingLimits(stream = 100_000, together = 100_000, objects = 10))

		shouldThrow<ObjectsTooLargeException> {
			budget.during { visibleSignatureImage(InMemoryDocument(document()), box, Clock.System.now()) }
		}
		budget.exceeded shouldBe true
	}

	test("a document that cannot be signed at all keeps its own error, before a token is opened") {
		val encrypted = document {
			it.protect(StandardProtectionPolicy("owner", "user", AccessPermission()))
		}
		val damaged = "%PDF-1.7\nnothing that could be read as a document".encodeToByteArray()

		refusal(box, encrypted).shouldBeInstanceOf<SigningError.EncryptedDocument>()
		refusal(box, damaged).shouldBeInstanceOf<SigningError.MalformedDocument>()
	}
})
