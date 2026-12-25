package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pades.validation.PdfSignatureField
import eu.europa.esig.dss.pdf.PdfCMSRevision
import eu.europa.esig.dss.pdf.PdfDocTimestampRevision
import eu.europa.esig.dss.pdf.PdfSignatureRevision

/**
 * A signature [field] of a document under another [name] than the document gives it, by which DSS tells apart what it
 * would take for one signature otherwise ([withCopiesRenamed]).
 */
internal class RenamedSignatureField(
	field: PdfSignatureField,
	private val name: String,
) : PdfSignatureField(field.dictionary) {

	/** The name that DSS is to know the field by. */
	override fun getFieldName(): String = name
}

/**
 * These revisions of a document, in which no two signatures are the same to DSS, and no two document timestamps.
 *
 * DSS makes the identifier of a signature of the names of its fields, the time and the certificate it claims, and its
 * value, and goes by the identifier alone from then on. Anyone can add a field of the same name that holds a copy of
 * the signature which covers other bytes, and so does not verify. DSS would then name both as one in what it refuses,
 * and describe the first of the two only: the copy could hide the signature, or what is wrong with it. So each copy
 * gets a field name of its own here, by its place among them. It keeps that when something is added to the document.
 */
internal fun List<PdfRevision>.withCopiesRenamed(): List<PdfRevision> {
	val held = filterIsInstance<PdfCMSRevision>()
	val copies = held.groupBy { it.fields.names() to it.signatureValue() }.values.flatMap { it.drop(1) }
	val taken = held.mapTo(mutableSetOf()) { it.fields.names() }
	var number = 2
	val renamed = copies.associateWith { copy ->
		val field = copy.fields.first()
		val fields = generateSequence { "${field.fieldName} (${number++})" }
			.map { name -> listOf(RenamedSignatureField(field, name)) + copy.fields.drop(1) }
			.first { taken.add(it.names()) }
		copy.with(fields)
	}
	return map { renamed[it] ?: it }
}

/** The names of these fields as DSS puts them into an identifier. */
private fun List<PdfSignatureField>.names(): String = joinToString("") { "${it.fieldName}" }

/** The value of the signature in this revision, or `null` when it has none. */
private fun PdfCMSRevision.signatureValue(): String? =
	cms.signerInfos.signers.firstOrNull()?.signature?.toHexString()

/** This revision with [fields] in place of its own. */
private fun PdfCMSRevision.with(fields: List<PdfSignatureField>): PdfCMSRevision = when (this) {
	is PdfSignatureRevision -> PdfSignatureRevision(
		pdfSigDictInfo, compositeDssDictionary, dssDictionary, fields, signedData, previousRevision,
		areAllOriginalBytesCovered(),
	)
	is PdfDocTimestampRevision -> PdfDocTimestampRevision(
		pdfSigDictInfo, fields, signedData, previousRevision, areAllOriginalBytesCovered(),
	)
	else -> this
}
