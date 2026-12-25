package cz.pizavo.omnisign.data.repository

import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.shownInReport
import eu.europa.esig.dss.enumerations.VisualSignatureRotation
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.SignatureImageParameters
import eu.europa.esig.dss.pdf.modifications.DefaultPdfDifferencesFinder
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader
import eu.europa.esig.dss.pdf.pdfbox.visible.nativedrawer.NativePdfBoxVisibleSignatureDrawer
import eu.europa.esig.dss.pdf.visible.SignatureFieldDimensionAndPosition
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.SignatureOptions
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.time.Instant

/** The room DSS leaves on each side of a text, in PDF user units. A side of the box has to be longer than two of it. */
private const val TEXT_MARGIN = 5f

/**
 * The visible signature that [look] asks for on [document], for DSS to draw, or the refusal of what DSS could not draw,
 * which names the option of the CLI's `sign` at fault and what it may be. No other app draws a visible signature.
 *
 * The position counts from the top-left corner of the page as programs show it ([ShownPage]), and text and image are
 * upright there. [visibleSignatureText] gives the text.
 *
 * The box is measured by DSS itself, so this can be asked before a key is looked up, and then again for the signature.
 * Only a label in a box without a width or a height depends on the signer, whose name can still make it too wide.
 *
 * @param signingDate The signing time the signature claims, which a box without text or image shows.
 * @param signerName The name such a box gives the signer, empty as long as the signer is not known.
 * @throws java.io.IOException when the document cannot be read.
 */
@Suppress("ReturnCount")
internal fun visibleSignatureImage(
	document: InMemoryDocument,
	look: VisibleSignatureParameters,
	signingDate: Instant,
	signerName: String = "",
): Either<SigningError.InvalidParameters, SignatureImageParameters> {
	val text = visibleSignatureText(look, signerName, signingDate)
	val refusal = look.unusableNumber() ?: look.unusableText() ?: text?.let { look.unusableSize() }
	if (refusal != null) return refused(refusal).left()
	val image = SignatureImageParameters().apply {
		text?.let { textParameters = it }
		look.imagePath?.let { path ->
			val bytes = Either.catch { File(path).readBytes() }.getOrElse { return unreadable(path, it).left() }
			this.image = InMemoryDocument(bytes)
		}
	}
	UnpackingBudget.current?.countObjects(document)
	return PdfBoxDocumentReader(document).use { reader -> look.placeOn(reader, image) }
}

/** Put [image] where this look says on the page of [reader] it names, or say why it cannot be there. */
@Suppress("ReturnCount", "TooGenericExceptionCaught")
private fun VisibleSignatureParameters.placeOn(
	reader: PdfBoxDocumentReader,
	image: SignatureImageParameters,
): Either<SigningError.InvalidParameters, SignatureImageParameters> {
	val pages = reader.numberOfPages
	if (page !in 1..pages) return refused(noSuchPage(pages)).left()
	val shown = ShownPage(reader.getPDPage(page))
	image.fieldParameters.also { field ->
		field.page = page
		field.originX = x + shown.offsetX
		field.originY = y + shown.offsetY
		field.width = width
		field.height = height
		field.rotation = VisualSignatureRotation.AUTOMATIC
	}
	val box = try {
		SignatureOptions().use { options ->
			val drawer = NativePdfBoxVisibleSignatureDrawer().apply { init(image, reader.pdDocument, options) }
			drawer.buildSignatureFieldBox()
		}
	} catch (e: Exception) {
		val path = imagePath ?: throw e
		return refused(
			"--vis-image names the file '${shownInReport(path)}', which is not an image that a PDF can show. " +
				"Use a PNG or JPEG file.",
			e,
		).left()
	}
	pastTheEdge(shown, box)?.let { return refused(it).left() }
	if (DefaultPdfDifferencesFinder().isAnnotationBoxOverlapping(box.annotationBox, reader.getPdfAnnotations(page))) {
		return refused(
			"The visible signature would cover a link, a form field, a note or another signature on page $page. " +
				"Move it with --vis-x and --vis-y, or make it smaller with --vis-width and --vis-height.",
		).left()
	}
	return image.right()
}

/** What is wrong with the first of the numbers of this look that no box can have, or `null` when all can be. */
private fun VisibleSignatureParameters.unusableNumber(): String? =
	listOf("--vis-x" to x, "--vis-y" to y, "--vis-width" to width, "--vis-height" to height)
		.firstOrNull { (_, number) -> !number.isFinite() || number < 0 }
		?.let { (option, number) ->
			"$option is ${number.toString().removeSuffix(".0")}, but has to be a number of 0 or more."
		}

/** What is wrong with the text of this look, or `null` when a font can show it or it has none. */
private fun VisibleSignatureParameters.unusableText(): String? {
	val character = text?.takeUnless { it.isBlank() }?.let { visibleTextFont(it).leftOrNull() } ?: return null
	val code = "U+" + character.toString(16).uppercase().padStart(4, '0')
	val written = Character.toString(character)
	val name = if (shownInReport(written) == written) "'$written' ($code)" else "the character $code"
	return "--vis-text holds $name, which the visible signature cannot show. It shows Latin, Greek and Cyrillic " +
		"letters, digits, common signs and line breaks."
}

/** Which side of the box of this look leaves no room for a text, or `null` when both do or DSS chooses them. */
private fun VisibleSignatureParameters.unusableSize(): String? =
	listOf("--vis-width" to width, "--vis-height" to height)
		.firstOrNull { (_, side) -> side > 0 && side <= 2 * TEXT_MARGIN }
		?.let { (option, side) ->
			"$option is ${side.shown()}, which leaves no room for a text. It has to be more than " +
				"${(2 * TEXT_MARGIN).shown()}, or 0 for a box as large as the text."
		}

/** What is wrong with the page of this look in a document of so many [pages], none of which it names. */
private fun VisibleSignatureParameters.noSuchPage(pages: Int): String = when (pages) {
	0 -> "The document has no page that could show a visible signature."
	1 -> "--vis-page is $page, but has to be 1, as the document has one page."
	else -> "--vis-page is $page, but has to be from 1 to $pages, as the document has $pages pages."
}

/** Which edge of the [shown] page the [box] of this look reaches past, or `null` when it lies on the page. */
private fun VisibleSignatureParameters.pastTheEdge(shown: ShownPage, box: SignatureFieldDimensionAndPosition): String? {
	val boxWidth = if (shown.isOnItsSide) box.boxHeight else box.boxWidth
	val boxHeight = if (shown.isOnItsSide) box.boxWidth else box.boxHeight
	return when {
		x + boxWidth > shown.width + RoundingPositionChecker.TOLERANCE ->
			"The visible signature reaches past the right edge of page $page, which is ${shown.width.shown()} units " +
				"wide: it starts at --vis-x ${x.shown()} and is ${boxWidth.shown()} wide. Make --vis-x or " +
				"--vis-width smaller."

		y + boxHeight > shown.height + RoundingPositionChecker.TOLERANCE ->
			"The visible signature reaches past the bottom edge of page $page, which is ${shown.height.shown()} " +
				"units high: it starts at --vis-y ${y.shown()} and is ${boxHeight.shown()} high. Make --vis-y or " +
				"--vis-height smaller."

		else -> null
	}
}

/** The refusal of an image at [path] that cannot be read because of [cause]. */
private fun unreadable(path: String, cause: Throwable): SigningError.InvalidParameters =
	refused("--vis-image names the file '${shownInReport(path)}', which cannot be read.", cause)

/** The refusal that says [text], with the message of [cause] as its details. */
private fun refused(text: String, cause: Throwable? = null): SigningError.InvalidParameters =
	SigningError.InvalidParameters(LocalizableText.Literal(text), details = cause?.message, cause = cause)

/** This number as a message shows it: with two decimal places at most, and none that are 0 at the end. */
private fun Float.shown(): String =
	BigDecimal(toDouble()).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
