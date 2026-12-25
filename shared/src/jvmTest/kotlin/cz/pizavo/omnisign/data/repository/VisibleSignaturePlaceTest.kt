package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.SignatureLevel as DssSignatureLevel
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.SignatureImageParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import java.awt.Color
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * Verifies where a visible signature shows and that it is upright there, by drawing the signed page as programs show it
 * and looking for what the signature has put on it.
 */
class VisibleSignaturePlaceTest : FunSpec({

	val directory = tempdir()
	val set = LoopbackSigning(directory)
	afterSpec { set.close() }
	val signer = set.signer("OmniSign Visible Signer", keySize = 2048)

	/** An image whose four quarters differ, so that no turned or mirrored one looks like it. */
	val picture = File(directory, "picture.png").also { file ->
		val image = BufferedImage(60, 30, BufferedImage.TYPE_INT_RGB)
		image.createGraphics().apply {
			listOf(Color.RED, Color.GREEN, Color.BLUE, Color.BLACK).forEachIndexed { index, quarter ->
				color = quarter
				fillRect(index % 2 * 30, index / 2 * 15, 30, 15)
			}
			dispose()
		}
		ImageIO.write(image, "png", file)
	}.path

	val text = VisibleSignatureParameters(x = 50f, y = 40f, width = 200f, height = 50f, text = "Signed here")
	val image = text.copy(text = null, imagePath = picture)

	/** A PDF with one empty page of [whole] size, cut to [cut] and turned by [rotation]. */
	fun document(
		rotation: Int = 0,
		whole: PDRectangle = PDRectangle(400f, 600f),
		cut: PDRectangle? = null,
	): ByteArray = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			document.addPage(PDPage(whole).apply { this.rotation = rotation; cut?.let { cropBox = it } })
			document.save(out)
		}
	}.toByteArray()

	/** What a program shows of the only page of [document], one pixel for each unit. */
	fun shown(document: ByteArray): BufferedImage =
		Loader.loadPDF(document).use { PDFRenderer(it).renderImage(0, 1f, ImageType.RGB) }

	/** Sign [document] with a signature that shows as [look] says, and show its page. */
	suspend fun signed(document: ByteArray, look: VisibleSignatureParameters): BufferedImage {
		val parameters = set.parameters(signer, SignatureLevel.PADES_BASELINE_B, document).copy(visibleSignature = look)
		val signing = set.signing(signer, set.trusting(set.signerCa))
		return shown(signing.signDocument(parameters).shouldBeRight().outputBytes)
	}

	/** The part of this picture that is not white, or an empty rectangle when all of it is. */
	fun BufferedImage.ink(): Rectangle {
		val marked = (0 until height).flatMap { y ->
			(0 until width).filter { x -> getRGB(x, y) != Color.WHITE.rgb }.map { x -> x to y }
		}
		if (marked.isEmpty()) return Rectangle()
		val left = marked.minOf { it.first }
		val top = marked.minOf { it.second }
		return Rectangle(left, top, marked.maxOf { it.first } - left + 1, marked.maxOf { it.second } - top + 1)
	}

	/** How much the pixels of this and the [other] picture differ within [part], from 0 to 255, on average. */
	fun BufferedImage.differenceFrom(other: BufferedImage, part: Rectangle): Double =
		(part.y until part.y + part.height).flatMap { y ->
			(part.x until part.x + part.width).map { x ->
				val (one, two) = Color(getRGB(x, y)) to Color(other.getRGB(x, y))
				(abs(one.red - two.red) + abs(one.green - two.green) + abs(one.blue - two.blue)) / 3.0
			}
		}.average()

	/** What DSS alone draws on [document] for [look], where OmniSign put every signature before it turned any. */
	fun drawnByDss(document: ByteArray, look: VisibleSignatureParameters): BufferedImage {
		val service = PAdESService(CommonCertificateVerifier()).apply { setPdfObjFactory(PdfBoxNativeObjectFactory()) }
		val input = InMemoryDocument(document)
		return Pkcs12SignatureToken(signer.p12, KeyStore.PasswordProtection("test1234".toCharArray())).use { token ->
			val key = token.keys.single()
			val parameters = PAdESSignatureParameters().apply {
				setSignatureLevel(DssSignatureLevel.PAdES_BASELINE_B)
				setDigestAlgorithm(DigestAlgorithm.SHA256)
				setSigningCertificate(key.certificate)
				imageParameters = SignatureImageParameters().apply {
					fieldParameters.page = look.page
					fieldParameters.originX = look.x
					fieldParameters.originY = look.y
					fieldParameters.width = look.width
					fieldParameters.height = look.height
					look.text?.let { textParameters.text = it }
					look.imagePath?.let { this.image = InMemoryDocument(File(it).readBytes()) }
				}
			}
			val value = token.sign(service.getDataToSign(input, parameters), DigestAlgorithm.SHA256, key)
			shown(service.signDocument(input, parameters, value).openStream().use { it.readAllBytes() })
		}
	}

	test("the first signature on a plain page starts where its position says, counted from the top-left corner") {
		val ink = signed(document(), image).ink()

		(ink.x to ink.y) shouldBe (50 to 40)
		(ink.width to ink.height) shouldBe (200 to 50)
	}

	test("a signature lies at the same place and upright on every page, however the page is turned and cut") {
		val whole = PDRectangle(400f, 600f)
		val cut = PDRectangle(30f, 70f, 330f, 480f)
		val shifted = PDRectangle(-100f, -50f, 400f, 600f)
		val expected = listOf(text, image).associateWith { signed(document(), it) }

		listOf(whole to null, whole to cut, shifted to null, shifted to PDRectangle(-60f, 20f, 330f, 480f))
			.forEach { (size, shownPart) ->
				listOf(0, 90, 180, 270).forEach { rotation ->
					expected.forEach { (look, plain) ->
						withClue("$size cut to $shownPart, turned by $rotation, $look") {
							val page = signed(document(rotation, size, shownPart), look)

							val (ink, plainInk) = page.ink() to plain.ink()
							abs(ink.x - plainInk.x) + abs(ink.y - plainInk.y) shouldBeLessThan 2
							abs(ink.width - plainInk.width) + abs(ink.height - plainInk.height) shouldBeLessThan 3
							page.differenceFrom(plain, plainInk) shouldBeLessThan 12.0
						}
					}
				}
			}
	}

	test("a signature on a page that is neither turned nor cut looks as DSS alone draws it there") {
		listOf(
			text,
			text.copy(width = 0f, height = 0f),
			text.copy(width = 40f, height = 12f),
			text.copy(text = "Signed\nby the faculty", height = 0f),
			image,
			image.copy(width = 0f, height = 0f),
			text.copy(imagePath = picture),
			text.copy(x = 200f, y = 550f),
		).forEach { look ->
			withClue(look) {
				val page = signed(document(), look)
				val before = drawnByDss(document(), look)

				page.differenceFrom(before, Rectangle(0, 0, page.width, page.height)) shouldBe 0.0
				page.ink().isEmpty shouldBe false
			}
		}
	}

	test("a signature right in a corner of a turned page is drawn there, whatever rounding makes of its position") {
		val whole = PDRectangle(595.32f, 841.92f)
		val side = 128.4f

		listOf(0, 90, 180, 270).forEach { rotation ->
			val (width, height) = if (rotation % 180 == 0) whole.width to whole.height else whole.height to whole.width
			listOf(0f, width - side).forEach { x ->
				listOf(0f, height - side).forEach { y ->
					withClue("turned by $rotation, at $x and $y") {
						val look = image.copy(x = x, y = y, width = side, height = side)
						val ink = signed(document(rotation, whole), look).ink()

						abs(ink.x - x) + abs(ink.y - y) shouldBeLessThan 3f
						abs(ink.width - side) + abs(ink.height - side) shouldBeLessThan 5f
					}
				}
			}
		}
	}
})
