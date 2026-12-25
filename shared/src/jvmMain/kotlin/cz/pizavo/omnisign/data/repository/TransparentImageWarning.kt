package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject
import java.io.InputStream
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException

/** The namespace of what the metadata of a document say of its conformance to PDF/A. */
private const val PDFA_IDENTIFICATION = "http://www.aiim.org/pdfa/ns/id/"

/** The name in [PDFA_IDENTIFICATION] of the part of PDF/A that a document conforms to. */
private const val PART = "part"

/**
 * The warning that [document], which says that it conforms to PDF/A-1, will not do so any more once the visible
 * signature shows [image], or `null` when the image changes nothing about that or there is none.
 *
 * PDF/A-1 allows no transparency, where the later parts do. PDFBox gives every image with an alpha channel a mask
 * for it, whether or not anything shows through. Only the CLI takes an image, so the warning names its option.
 *
 * @throws java.io.IOException when the document or the image cannot be read.
 */
internal fun transparentImageWarning(document: DSSDocument, image: DSSDocument?): LocalizableText? =
	if (image != null && image.getsMask() && document.claimsFirstPart()) {
		LocalizableText.Literal(
			"This document says that it conforms to PDF/A-1, which allows no transparency, and the image that " +
				"--vis-image names has an alpha channel. The signed document does not conform to PDF/A-1 any more. " +
				"To keep it conformant, sign it with an image without transparency, such as a JPEG file.",
		)
	} else {
		null
	}

/** Whether PDFBox, which DSS draws the visible signature with, gives this image a mask for its transparency. */
private fun DSSDocument.getsMask(): Boolean = PDDocument().use { blank ->
	PDImageXObject.createFromByteArray(blank, openStream().use(InputStream::readAllBytes), name)
		.cosObject.containsKey(COSName.SMASK)
}

/** Whether the metadata of this document say that it conforms to PDF/A-1. */
private fun DSSDocument.claimsFirstPart(): Boolean {
	UnpackingBudget.current?.countObjects(this)
	return PdfBoxDocumentReader(this).use { reader ->
		reader.pdDocument.documentCatalog.metadata?.createInputStream()?.use(::namesFirstPart) == true
	}
}

/**
 * Whether [metadata] name 1 as the part of PDF/A, in an element or in an attribute, as XMP allows both. Metadata that
 * are no XML name none. A DTD in them is passed over, so an entity cannot bring in another file.
 */
private fun namesFirstPart(metadata: InputStream): Boolean = try {
	val xml = XMLInputFactory.newDefaultFactory().apply { setProperty(XMLInputFactory.SUPPORT_DTD, false) }
		.createXMLStreamReader(metadata)
	var named: String? = null
	while (named == null && xml.hasNext()) {
		if (xml.next() != XMLStreamConstants.START_ELEMENT) continue
		val isPart = xml.localName == PART && xml.namespaceURI == PDFA_IDENTIFICATION
		named = if (isPart) xml.elementText else xml.getAttributeValue(PDFA_IDENTIFICATION, PART)
	}
	named?.trim() == "1"
} catch (_: XMLStreamException) {
	false
}
