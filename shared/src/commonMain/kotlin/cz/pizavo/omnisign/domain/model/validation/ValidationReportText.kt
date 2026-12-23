package cz.pizavo.omnisign.domain.model.validation

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.signature.displayLabel
import cz.pizavo.omnisign.domain.model.signature.roleLabel
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.formatDate
import cz.pizavo.omnisign.domain.model.value.formatDateTime
import kotlin.time.Instant

/** What the report writes for a date it does not know, in place of the date. */
private const val UNKNOWN_DATE = "Unknown"

/**
 * Render this [ValidationReport] as a human-readable plain-text summary.
 *
 * The format mirrors what desktop users see when they export a validation report as `.txt`:
 * a header, a block per signature, a document-level timestamps block, and finally any
 * trusted-list warnings. A signature's block gives its indication, signer, level, time,
 * qualification, trust tier, EU LOTL membership and algorithms; then its messages (errors,
 * warnings, qualification errors, qualification warnings, information and qualification
 * information); then its certificate details, the certificate chain and the revocation evidence;
 * and last its signature timestamps. The document and archive timestamps go to the document-level
 * block. Every section header follows a blank line, even when it
 * comes straight after the notice that the document has no signatures. The result is a pure
 * projection of the domain model — no DSS interaction, no I/O — so it is safe to call on any
 * Kotlin target and is the natural pairing of [cz.pizavo.omnisign.domain.model.validation.json.toJsonReport]
 * for callers that want a text equivalent.
 *
 * Every value the report takes from the document, its certificates or the validator, such as the
 * signer's name, a distinguished name or a message, is written with [shownInReport]. A line break,
 * a terminal's escape sequence or a mark that turns the direction of text in such a value therefore
 * shows as a `\u` escape rather than starting a line that reads like one of the report's own. Only
 * a certificate detail whose value spans lines, such as an ASN.1 dump, keeps its line breaks, with
 * each further line indented beneath its field.
 *
 * A date the validation could not find, such as the validity of a signing certificate the signature
 * does not carry, reads "Unknown".
 *
 * @param detailed When `true`, each signature and timestamp opens with the identifier DSS gives it,
 *   under which the raw DSS reports list it too, and every certificate in a chain is followed by its
 *   full parsed dump — each [cz.pizavo.omnisign.domain.model.signature.CertificateDetailSection] and
 *   field; when `false`, no identifier is written, and the chain is a one-line-per-certificate
 *   summary (role, common name, trust source).
 * @param dateFormat Date style of every date and time the report shows, such as the format the user
 *   chose with the CLI's `config date-format` or in the app's settings. [DateFormat.SYSTEM] names
 *   the day and the month in English, the language of the rest of the report.
 * @return Multi-line text representation of the report. Every line ends with `\n`, on every
 *   platform.
 */
fun ValidationReport.toPlainText(
	detailed: Boolean = false,
	dateFormat: DateFormat = DateFormat.SYSTEM,
): String = buildString {
	/**
	 * Append the details of the timestamp [ts], each line indented by [pad]: its identifier in a
	 * detailed report, its indication, production time, qualification and TSA, its certificate
	 * chain, and its messages.
	 */
	fun StringBuilder.appendTimestampDetails(ts: TimestampValidationResult, pad: String) {
		if (detailed) appendLine("${pad}ID:              ${ts.timestampId.shown()}")
		appendLine("${pad}Indication:      ${ts.indication}")
		ts.subIndication?.let { appendLine("${pad}Sub-indication:  ${it.shown()}") }
		appendLine("${pad}Production time: ${ts.productionTime.dateTimeOrUnknown(dateFormat)}")
		ts.qualification?.let { appendLine("${pad}Qualification:   ${it.shown()}") }
		ts.tsaSubjectDN?.let { appendLine("${pad}TSA:             ${it.shown()}") }
		if (ts.euLotlBacked) appendLine("${pad}EU LOTL:         Yes")
		appendCertificateChain(ts.chain, TrustedCertificateType.TSA, pad, detailed)
		if (ts.errors.isNotEmpty()) {
			appendLine("${pad}Errors:")
			ts.errors.forEach { appendLine("$pad  • ${it.english().shown()}") }
		}
		if (ts.warnings.isNotEmpty()) {
			appendLine("${pad}Warnings:")
			ts.warnings.forEach { appendLine("$pad  • ${it.english().shown()}") }
		}
		if (ts.infos.isNotEmpty()) {
			appendLine("${pad}Information:")
			ts.infos.forEach { appendLine("$pad  • ${it.shown()}") }
		}
	}

	/**
	 * Append a signature's [messages] under the heading [title], one bulleted line each, or nothing
	 * when there are none.
	 */
	fun StringBuilder.appendMessages(title: String, messages: List<String>) {
		if (messages.isEmpty()) return
		appendLine("  $title:")
		messages.forEach { appendLine("    • ${it.shown()}") }
	}

	appendLine("OmniSign — Validation Report")
	appendLine("════════════════════════════════════════")
	appendLine("Document:        ${documentName.shown()}")
	appendLine("Validation time: ${validationTime.formatDateTime(dateFormat = dateFormat)}")
	appendLine("Overall result:  $overallResult")
	if (overallTrustTier != SignatureTrustTier.NOT_QUALIFIED) {
		appendLine("Trust tier:      ${overallTrustTier.label().english()}")
	}
	appendLine()
	if (notices.isNotEmpty()) {
		notices.forEach { appendLine("⚠ ${it.english().shown()}") }
		appendLine()
	}

	if (signatures.isEmpty()) {
		appendLine("No signatures found in the document.")
		appendLine()
	} else {
		signatures.forEachIndexed { index, sig ->
			appendLine("── Signature ${index + 1} of ${signatures.size} ──")
			if (detailed) appendLine("  ID:             ${sig.signatureId.shown()}")
			appendLine("  Indication:     ${sig.indication}")
			sig.subIndication?.let { appendLine("  Sub-indication: ${it.shown()}") }
			appendLine("  Signed by:      ${sig.signedBy.shown()}")
			appendLine("  Level:          ${sig.signatureLevel.shown()}")
			appendLine("  Time:           ${sig.signatureTime.dateTimeOrUnknown(dateFormat)}")
			sig.signatureQualification?.let { appendLine("  Qualification:  ${it.shown()}") }
			if (sig.trustTier != SignatureTrustTier.NOT_QUALIFIED) {
				appendLine("  Trust tier:     ${sig.trustTier.label().english()}")
			}
			if (sig.euLotlBacked) {
				appendLine("  EU LOTL:        Yes")
			}
			sig.hashAlgorithm?.let { appendLine("  Hash algorithm: ${it.shown()}") }
			sig.encryptionAlgorithm?.let { appendLine("  Encryption:     ${it.shown()}") }
			appendMessages("Errors", sig.errors.map { it.english() })
			appendMessages("Warnings", sig.warnings.map { it.english() })
			appendMessages("Qualification Errors", sig.qualificationErrors)
			appendMessages("Qualification Warnings", sig.qualificationWarnings)
			appendMessages("Information", sig.infos)
			appendMessages("Qualification Information", sig.qualificationInfos + (sig.trustTier.qscdResidenceInfo()?.let { listOf(it.english()) } ?: emptyList()))
			appendLine()
			appendLine("  Certificate:")
			appendLine("    Subject:      ${sig.certificate.subjectDN.shown()}")
			appendLine("    Issuer:       ${sig.certificate.issuerDN.shown()}")
			appendLine("    Serial:       ${sig.certificate.serialNumber.shown()}")
			appendLine("    Valid from:   ${sig.certificate.validFrom.dateOrUnknown(dateFormat)}")
			appendLine("    Valid to:     ${sig.certificate.validTo.dateOrUnknown(dateFormat)}")
			if (sig.certificate.keyUsages.isNotEmpty()) {
				appendLine("    Key usages:   ${sig.certificate.keyUsages.joinToString().shown()}")
			}
			sig.certificate.publicKeyAlgorithm?.let { appendLine("    Public key:   ${it.shown()}") }
			sig.certificate.sha256Fingerprint?.let { appendLine("    SHA-256:      ${it.shown()}") }
			appendCertificateChain(sig.certificate.chain, TrustedCertificateType.CA, "  ", detailed)
			if (sig.revocations.isNotEmpty()) {
				appendLine()
				appendLine("  Revocation:")
				sig.revocations.revocationConclusion(sig.signatureTime, dateFormat)?.let {
					appendLine("    ${it.english().shown()}")
				}
				val labelWidth = sig.revocations.flatMap { it.displayRows() }.maxOf { it.first.english().length } + 1
				sig.revocations.forEach { revocation ->
					appendLine()
					revocation.displayRows(dateFormat).forEach { (label, value) ->
						appendLine("    ${"${label.english()}:".padEnd(labelWidth)} ${value.english().shown()}")
					}
				}
			}
			if (sig.timestamps.isNotEmpty()) {
				appendLine()
				appendLine("  Timestamps (${sig.timestamps.size}):")
				sig.timestamps.forEachIndexed { tsIndex, ts ->
					appendLine("    ${tsIndex + 1}. ${ts.type.shown()}")
					appendTimestampDetails(ts, "      ")
				}
			}
			appendLine()
		}
	}

	if (timestamps.isNotEmpty()) {
		appendLine("── Document Timestamps ──")
		timestamps.forEachIndexed { index, ts ->
			appendLine("  ${index + 1}. ${ts.type.shown()}")
			appendTimestampDetails(ts, "    ")
			appendLine()
		}
	}

	if (tlWarnings.isNotEmpty()) {
		appendLine("── Trusted List Warnings ──")
		tlWarnings.forEach { appendLine("  ⚠ ${it.english().shown()}") }
	}
}

/**
 * Append [chain] to this builder, rendered top-down for reading — the trust anchor first, the
 * end-entity last (the reverse of the leaf-first storage order) — one line per certificate carrying
 * its [roleLabel], common name, and any trust sources. When [detailed], each certificate is followed
 * by its full parsed dump (every [cz.pizavo.omnisign.domain.model.signature.CertificateDetailSection]
 * and field, each value's continuation lines indented). Renders nothing when [chain] is empty.
 *
 * @param leafRole What the chain anchors, used to label the leaf — [TrustedCertificateType.TSA] for a
 *   timestamp's chain, otherwise a signature's.
 * @param pad Indentation for the "Certificate chain:" header; entries and details nest beneath it.
 * @param detailed Whether to append each certificate's full parsed dump under its summary line.
 */
private fun StringBuilder.appendCertificateChain(
	chain: List<CertificateChainLink>,
	leafRole: TrustedCertificateType,
	pad: String,
	detailed: Boolean,
) {
	if (chain.isEmpty()) return
	val entryPad = "$pad  "
	val sectionPad = "$entryPad  "
	val fieldPad = "$sectionPad  "
	appendLine("${pad}Certificate chain:")
	for (index in chain.indices.reversed()) {
		val link = chain[index]
		val role = link.roleLabel(isLeaf = index == 0, isTop = index == chain.lastIndex, leafRole = leafRole).english()
		val trust = if (link.trustedVia.isEmpty()) {
			""
		} else {
			" [trusted via ${link.trustedVia.joinToString(", ") { it.displayLabel().english().shown() }}]"
		}
		appendLine("$entryPad${role}: ${(link.commonName ?: link.subjectDN).shown()}$trust")
		if (detailed) {
			link.details.forEach { section ->
				appendLine("$sectionPad${section.title.shown()}:")
				section.fields.forEach { field ->
					val valueLines = field.value.split("\n").map { it.shown() }
					appendLine("$fieldPad${field.label.shown()}: ${valueLines.first()}")
					valueLines.drop(1).forEach { appendLine("$fieldPad  $it") }
				}
			}
		}
	}
}

/** This instant as a date in [dateFormat], or [UNKNOWN_DATE] when it is not known. */
private fun Instant?.dateOrUnknown(dateFormat: DateFormat): String =
	this?.formatDate(dateFormat = dateFormat) ?: UNKNOWN_DATE

/** This instant as a date and time in [dateFormat], or [UNKNOWN_DATE] when it is not known. */
private fun Instant?.dateTimeOrUnknown(dateFormat: DateFormat): String =
	this?.formatDateTime(dateFormat = dateFormat) ?: UNKNOWN_DATE

/**
 * This value as the report writes it, on the line it shares with its label: see [shownInReport].
 */
private fun String.shown(): String = shownInReport(this)
