package cz.pizavo.omnisign.data.repository

import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm
import org.apache.pdfbox.pdmodel.interactive.form.PDSignatureField
import java.io.ByteArrayOutputStream

/** The name of the signature field that [lockedFieldPdf] makes. */
internal const val LOCKED_FIELD = "Approval"

/**
 * A document of one page whose only signature field, [LOCKED_FIELD], is empty and has [lock], which locks fields of the
 * document as soon as the field is signed.
 */
internal fun lockedFieldPdf(lock: COSDictionary?): ByteArray = ByteArrayOutputStream().also { out ->
	PDDocument().use { document ->
		val page = PDPage().also(document::addPage)
		val form = PDAcroForm(document).also { document.documentCatalog.acroForm = it }
		val field = PDSignatureField(form).apply {
			partialName = LOCKED_FIELD
			lock?.let { cosObject.setItem(COSName.getPDFName("Lock"), it) }
		}
		val widget = field.widgets.single().also { it.page = page }
		form.fields = listOf(field)
		page.annotations = listOf(widget)
		document.save(out)
	}
}.toByteArray()

/**
 * The lock of a signature field that says with [action], `All`, `Include` or `Exclude`, which of the [fields] it locks,
 * and with [permission] which changes to the document it allows, `1` for none. It states its type when it is [typed].
 */
internal fun fieldLock(action: String, permission: Int?, vararg fields: String, typed: Boolean = true): COSDictionary =
	COSDictionary().apply {
		if (typed) setItem(COSName.TYPE, COSName.getPDFName("SigFieldLock"))
		setItem(COSName.getPDFName("Action"), COSName.getPDFName(action))
		permission?.let { setItem(COSName.P, COSInteger.get(it.toLong())) }
		if (fields.isNotEmpty()) {
			setItem(COSName.FIELDS, COSArray().apply { fields.forEach { add(COSString(it)) } })
		}
	}
