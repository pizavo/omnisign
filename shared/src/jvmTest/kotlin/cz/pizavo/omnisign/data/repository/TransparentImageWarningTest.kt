package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.ObjectsTooLargeException
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.data.pdf.UnpackingLimits
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import eu.europa.esig.dss.model.InMemoryDocument
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDMetadata
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO

/**
 * Verifies that signing warns when the image of a visible signature has an alpha channel and the document says that it
 * conforms to PDF/A-1, which allows no transparency, and in no other case.
 */
class TransparentImageWarningTest : FunSpec({

	val identification = "http://www.aiim.org/pdfa/ns/id/"

	/** An image of the [type] of [BufferedImage] in the [format] of a file. */
	fun image(type: Int, format: String = "png"): ByteArray = ByteArrayOutputStream()
		.also { ImageIO.write(BufferedImage(20, 10, type), format, it) shouldBe true }.toByteArray()

	/** A document with [metadata], or without any. */
	fun document(metadata: String?): ByteArray = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			metadata?.let { document.documentCatalog.metadata = PDMetadata(document, it.byteInputStream()) }
			document.save(out)
		}
	}.toByteArray()

	/** XMP metadata that hold [entries] and give their description [attributes]. */
	fun metadata(entries: String = "", attributes: String = "", namespace: String = identification): String =
		"""
		<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
		<x:xmpmeta xmlns:x="adobe:ns:meta/">
		<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
		<rdf:Description rdf:about="" xmlns:pdfaid="$namespace" $attributes>$entries</rdf:Description>
		</rdf:RDF>
		</x:xmpmeta>
		<?xpacket end="w"?>
		""".trimIndent()

	/** The warning about an image with an alpha channel, or [image], in a document with [metadata]. */
	fun warning(metadata: String?, image: ByteArray? = image(BufferedImage.TYPE_INT_ARGB)): String? =
		transparentImageWarning(InMemoryDocument(document(metadata)), image?.let(::InMemoryDocument))?.english()

	val partOne = metadata("<pdfaid:part>1</pdfaid:part><pdfaid:conformance>B</pdfaid:conformance>")

	test("an image with an alpha channel in a PDF/A-1 document is warned of, with its option and what to use") {
		val warning = warning(partOne).shouldNotBeNull()

		warning shouldContain "PDF/A-1"
		warning shouldContain "--vis-image"
		warning shouldContain "an image without transparency"
	}

	test("the part counts as an attribute too, and with space around it") {
		warning(metadata(attributes = "pdfaid:part=\"1\" pdfaid:conformance=\"A\"")).shouldNotBeNull()
		warning(metadata("<pdfaid:part> 1\n</pdfaid:part>")).shouldNotBeNull()
	}

	test("an image without an alpha channel, and none at all, are not warned of") {
		warning(partOne, image(BufferedImage.TYPE_INT_RGB)).shouldBeNull()
		warning(partOne, image(BufferedImage.TYPE_INT_RGB, "jpg")).shouldBeNull()
		warning(partOne, image = null).shouldBeNull()
	}

	test("a document that names no part or a later one, or whose metadata are something else, is not warned of") {
		listOf(
			null,
			metadata(),
			metadata("<pdfaid:part>2</pdfaid:part>"),
			metadata("<pdfaid:part>3</pdfaid:part>"),
			metadata("<pdfaid:conformance>1</pdfaid:conformance>"),
			metadata("<pdfaid:part>1</pdfaid:part>", namespace = "http://www.aiim.org/pdfua/ns/id/"),
			"no XML",
			"",
		).forEach { warning(it).shouldBeNull() }
	}

	test("an entity of the metadata's own is not read from another file") {
		val secret = File(tempdir(), "part.txt").apply { writeText("1") }
		val reading = "<!DOCTYPE x [<!ENTITY part SYSTEM \"${secret.toURI()}\">]>" +
			"<x xmlns:pdfaid=\"$identification\"><pdfaid:part>&part;</pdfaid:part></x>"

		warning(reading).shouldBeNull()
	}

	test("a document whose objects take too much memory is refused before its metadata are read") {
		val budget = UnpackingBudget(UnpackingLimits(stream = 100_000, together = 100_000, objects = 10))

		shouldThrow<ObjectsTooLargeException> { budget.during { warning(partOne) } }
	}

	test("signing gives the warning, and signs all the same") {
		LoopbackSigning(tempdir()).use { set ->
			val signer = set.signer("OmniSign Test Signer", keySize = 2048)
			val picture = File(tempdir(), "logo.png").apply { writeBytes(image(BufferedImage.TYPE_INT_ARGB)) }
			val look = VisibleSignatureParameters(x = 50f, y = 40f, width = 100f, height = 50f)

			/** The warnings of a signature with [look] in a PDF/A-1 document. */
			suspend fun warnings(look: VisibleSignatureParameters) = set.signing(signer, set.trusting(set.signerCa))
				.signDocument(
					set.parameters(signer, SignatureLevel.PADES_BASELINE_B, document(partOne))
						.copy(visibleSignature = look),
				).shouldBeRight().warnings

			warnings(look.copy(imagePath = picture.path)).count { "--vis-image" in it } shouldBe 1
			warnings(look.copy(text = "Signed")).count { "--vis-image" in it } shouldBe 0
		}
	}
})
