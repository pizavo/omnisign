package cz.pizavo.omnisign.domain.model.validation

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.signature.displayLabel
import cz.pizavo.omnisign.domain.model.signature.roleLabel
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.formatDate
import cz.pizavo.omnisign.domain.model.value.formatDateTime
import kotlin.time.Instant

/** How wide the labels of a certificate's block are at least, wider than the longest needs in English. */
private const val CERTIFICATE_LABEL_WIDTH = 13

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
 * Every heading, label and message of OmniSign's own is written with [render], which by default gives
 * the English the CLI prints. The desktop and web apps pass one that gives the language of the app,
 * with [language] for the dates. The columns widen where a language's labels need it. DSS's own messages
 * are in the language the document was validated in, and DSS's codes, such as a sub-indication, and the
 * labels in the dump of a certificate are the same in every language.
 *
 * @param detailed When `true`, each signature and timestamp opens with the identifier DSS gives it,
 *   under which the raw DSS reports list it too, and every certificate in a chain is followed by its
 *   full parsed dump — each [cz.pizavo.omnisign.domain.model.signature.CertificateDetailSection] and
 *   field; when `false`, no identifier is written, and the chain is a one-line-per-certificate
 *   summary (role, common name, trust source).
 * @param dateFormat Date style of every date and time the report shows, such as the format the user
 *   chose with the CLI's `config date-format` or in the app's settings.
 * @param language BCP 47 tag of the language in which [DateFormat.SYSTEM] names the day and the month,
 *   or `null` for English. It has to be the language [render] gives.
 * @param render Gives the text of a heading, a label or a message.
 * @return Multi-line text representation of the report. Every line ends with `\n`, on every
 *   platform.
 */
fun ValidationReport.toPlainText(
	detailed: Boolean = false,
	dateFormat: DateFormat = DateFormat.SYSTEM,
	language: String? = null,
	render: (LocalizableText) -> String = LocalizableText::english,
): String = buildString {
	/** The text of [key] with [args], in the report's language. */
	fun text(key: MessageKey, vararg args: String): String = render(LocalizableText.of(key, *args))

	/** [instant] as a date and time, or the word for one that is not known. */
	fun dateTime(instant: Instant?): String =
		instant?.formatDateTime(dateFormat = dateFormat, language = language) ?: text(MessageKey.REPORT_DATE_UNKNOWN)

	/** [instant] as a date, or the word for one that is not known. */
	fun date(instant: Instant?): String =
		instant?.formatDate(dateFormat = dateFormat, language = language) ?: text(MessageKey.REPORT_DATE_UNKNOWN)

	/** The width the labels of [keys] need, each with its colon, for the values after them to line up. */
	fun widthOf(vararg keys: MessageKey): Int = keys.maxOf { text(it).length } + 1

	/** Append a line indented by [pad]: [label] in a column [width] wide, and [value]. */
	fun StringBuilder.appendField(pad: String, width: Int, label: String, value: String) {
		appendLine("$pad${"$label:".padEnd(width)} $value")
	}

	/**
	 * Append [messages] under the heading [title], one bulleted line each, all indented by [pad], or
	 * nothing when there are none.
	 */
	fun StringBuilder.appendMessages(pad: String, title: MessageKey, messages: List<String>) {
		if (messages.isEmpty()) return
		appendLine("$pad${text(title)}:")
		messages.forEach { appendLine("$pad  • ${it.shown()}") }
	}

	val timestampWidth = widthOf(
		MessageKey.REPORT_LABEL_INDICATION,
		MessageKey.REPORT_LABEL_SUB_INDICATION,
		MessageKey.REPORT_LABEL_PRODUCTION_TIME,
		MessageKey.REPORT_LABEL_QUALIFICATION,
	)

	/**
	 * Append the details of the timestamp [ts], each line indented by [pad]: its identifier in a
	 * detailed report, its indication, production time, qualification and TSA, its certificate
	 * chain, and its messages.
	 */
	fun StringBuilder.appendTimestampDetails(ts: TimestampValidationResult, pad: String) {
		/** Append the field [label] of this timestamp with [value]. */
		fun field(label: String, value: String) = appendField(pad, timestampWidth, label, value)

		if (detailed) field("ID", ts.timestampId.shown())
		field(text(MessageKey.REPORT_LABEL_INDICATION), render(ts.indication.reportText()))
		ts.subIndication?.let { field(text(MessageKey.REPORT_LABEL_SUB_INDICATION), it.shown()) }
		field(text(MessageKey.REPORT_LABEL_PRODUCTION_TIME), dateTime(ts.productionTime))
		ts.qualification?.let { field(text(MessageKey.REPORT_LABEL_QUALIFICATION), it.shown()) }
		ts.tsaSubjectDN?.let { field("TSA", it.shown()) }
		if (ts.euLotlBacked) field("EU LOTL", text(MessageKey.REPORT_YES))
		appendCertificateChain(ts.chain, TrustedCertificateType.TSA, pad, detailed, render)
		appendMessages(pad, MessageKey.REPORT_SECTION_ERRORS, ts.errors.map(render))
		appendMessages(pad, MessageKey.REPORT_SECTION_WARNINGS, ts.warnings.map(render))
		appendMessages(pad, MessageKey.REPORT_SECTION_QUALIFICATION_ERRORS, ts.qualificationErrors)
		appendMessages(pad, MessageKey.REPORT_SECTION_QUALIFICATION_WARNINGS, ts.qualificationWarnings)
		appendMessages(pad, MessageKey.REPORT_SECTION_INFORMATION, ts.infos)
		appendMessages(pad, MessageKey.REPORT_SECTION_QUALIFICATION_INFORMATION, ts.qualificationInfos)
	}

	val headerWidth = widthOf(
		MessageKey.REPORT_LABEL_DOCUMENT,
		MessageKey.REPORT_LABEL_VALIDATION_TIME,
		MessageKey.REPORT_LABEL_OVERALL_RESULT,
		MessageKey.REPORT_LABEL_TRUST_TIER,
	)
	appendLine(text(MessageKey.REPORT_TITLE))
	appendLine("════════════════════════════════════════")
	appendField("", headerWidth, text(MessageKey.REPORT_LABEL_DOCUMENT), documentName.shown())
	appendField("", headerWidth, text(MessageKey.REPORT_LABEL_VALIDATION_TIME), dateTime(validationTime))
	appendField("", headerWidth, text(MessageKey.REPORT_LABEL_OVERALL_RESULT), render(overallResult.reportText()))
	if (overallTrustTier != SignatureTrustTier.NOT_QUALIFIED) {
		appendField("", headerWidth, text(MessageKey.REPORT_LABEL_TRUST_TIER), render(overallTrustTier.label()))
	}
	appendLine()
	if (notices.isNotEmpty()) {
		notices.forEach { appendLine("⚠ ${render(it).shown()}") }
		appendLine()
	}

	if (signatures.isEmpty()) {
		appendLine(text(MessageKey.REPORT_NO_SIGNATURES_FOUND))
		appendLine()
	} else {
		val signatureWidth = widthOf(
			MessageKey.REPORT_LABEL_INDICATION,
			MessageKey.REPORT_LABEL_SUB_INDICATION,
			MessageKey.REPORT_LABEL_SIGNED_BY,
			MessageKey.REPORT_LABEL_LEVEL,
			MessageKey.REPORT_LABEL_TIME,
			MessageKey.REPORT_LABEL_QUALIFICATION,
			MessageKey.REPORT_LABEL_TRUST_TIER,
			MessageKey.REPORT_LABEL_HASH_ALGORITHM,
			MessageKey.REPORT_LABEL_ENCRYPTION,
		)
		val certificateWidth = widthOf(
			MessageKey.REPORT_LABEL_SUBJECT,
			MessageKey.REPORT_LABEL_ISSUER,
			MessageKey.REPORT_LABEL_SERIAL,
			MessageKey.REPORT_LABEL_VALID_FROM,
			MessageKey.REPORT_LABEL_VALID_TO,
			MessageKey.REPORT_LABEL_KEY_USAGES,
			MessageKey.REPORT_LABEL_PUBLIC_KEY,
		).coerceAtLeast(CERTIFICATE_LABEL_WIDTH)

		/** Append the field [label] of a signature with [value]. */
		fun field(label: String, value: String) = appendField("  ", signatureWidth, label, value)

		/** Append the field [label] of a signature's certificate with [value]. */
		fun certificateField(label: String, value: String) = appendField("    ", certificateWidth, label, value)

		signatures.forEachIndexed { index, sig ->
			val heading = text(MessageKey.REPORT_SECTION_SIGNATURE, "${index + 1}", "${signatures.size}")
			appendLine("── $heading ──")
			if (detailed) field("ID", sig.signatureId.shown())
			field(text(MessageKey.REPORT_LABEL_INDICATION), render(sig.indication.reportText()))
			sig.subIndication?.let { field(text(MessageKey.REPORT_LABEL_SUB_INDICATION), it.shown()) }
			field(text(MessageKey.REPORT_LABEL_SIGNED_BY), sig.signedBy.shown())
			field(text(MessageKey.REPORT_LABEL_LEVEL), sig.signatureLevel.shown())
			field(text(MessageKey.REPORT_LABEL_TIME), dateTime(sig.signatureTime))
			sig.signatureQualification?.let { field(text(MessageKey.REPORT_LABEL_QUALIFICATION), it.shown()) }
			if (sig.trustTier != SignatureTrustTier.NOT_QUALIFIED) {
				field(text(MessageKey.REPORT_LABEL_TRUST_TIER), render(sig.trustTier.label()))
			}
			if (sig.euLotlBacked) field("EU LOTL", text(MessageKey.REPORT_YES))
			sig.hashAlgorithm?.let { field(text(MessageKey.REPORT_LABEL_HASH_ALGORITHM), it.shown()) }
			sig.encryptionAlgorithm?.let { field(text(MessageKey.REPORT_LABEL_ENCRYPTION), it.shown()) }
			appendMessages("  ", MessageKey.REPORT_SECTION_ERRORS, sig.errors.map(render))
			appendMessages("  ", MessageKey.REPORT_SECTION_WARNINGS, sig.warnings.map(render))
			appendMessages("  ", MessageKey.REPORT_SECTION_QUALIFICATION_ERRORS, sig.qualificationErrors)
			appendMessages("  ", MessageKey.REPORT_SECTION_QUALIFICATION_WARNINGS, sig.qualificationWarnings)
			appendMessages("  ", MessageKey.REPORT_SECTION_INFORMATION, sig.infos)
			appendMessages(
				"  ",
				MessageKey.REPORT_SECTION_QUALIFICATION_INFORMATION,
				sig.qualificationInfos + listOfNotNull(sig.trustTier.qscdResidenceInfo()?.let(render)),
			)
			appendLine()
			appendLine("  ${text(MessageKey.REPORT_SECTION_CERTIFICATE)}:")
			certificateField(text(MessageKey.REPORT_LABEL_SUBJECT), sig.certificate.subjectDN.shown())
			certificateField(text(MessageKey.REPORT_LABEL_ISSUER), sig.certificate.issuerDN.shown())
			certificateField(text(MessageKey.REPORT_LABEL_SERIAL), sig.certificate.serialNumber.shown())
			certificateField(text(MessageKey.REPORT_LABEL_VALID_FROM), date(sig.certificate.validFrom))
			certificateField(text(MessageKey.REPORT_LABEL_VALID_TO), date(sig.certificate.validTo))
			if (sig.certificate.keyUsages.isNotEmpty()) {
				certificateField(
					text(MessageKey.REPORT_LABEL_KEY_USAGES),
					sig.certificate.keyUsages.joinToString { render(keyUsageText(it)).shown() },
				)
			}
			sig.certificate.publicKeyAlgorithm?.let {
				certificateField(text(MessageKey.REPORT_LABEL_PUBLIC_KEY), it.shown())
			}
			sig.certificate.sha256Fingerprint?.let { certificateField("SHA-256", it.shown()) }
			appendCertificateChain(sig.certificate.chain, TrustedCertificateType.CA, "  ", detailed, render)
			if (sig.revocations.isNotEmpty()) {
				appendLine()
				appendLine("  ${text(MessageKey.REPORT_SECTION_REVOCATION)}:")
				sig.revocations.revocationConclusion(sig.signatureTime, dateFormat, language)?.let {
					appendLine("    ${render(it).shown()}")
				}
				val checks = sig.revocations.map { it.displayRows(dateFormat, language) }
				val labelWidth = checks.flatten().maxOf { (label, _) -> render(label).length } + 1
				checks.forEach { rows ->
					appendLine()
					rows.forEach { (label, value) ->
						appendField("    ", labelWidth, render(label), render(value).shown())
					}
				}
			}
			if (sig.timestamps.isNotEmpty()) {
				appendLine()
				appendLine("  ${text(MessageKey.REPORT_SECTION_TIMESTAMPS, "${sig.timestamps.size}")}:")
				sig.timestamps.forEachIndexed { tsIndex, ts ->
					appendLine("    ${tsIndex + 1}. ${render(timestampTypeText(ts.type)).shown()}")
					appendTimestampDetails(ts, "      ")
				}
			}
			appendLine()
		}
	}

	if (timestamps.isNotEmpty()) {
		appendLine("── ${text(MessageKey.REPORT_SECTION_DOCUMENT_TIMESTAMPS)} ──")
		timestamps.forEachIndexed { index, ts ->
			appendLine("  ${index + 1}. ${render(timestampTypeText(ts.type)).shown()}")
			appendTimestampDetails(ts, "    ")
			appendLine()
		}
	}

	if (tlWarnings.isNotEmpty()) {
		appendLine("── ${text(MessageKey.REPORT_SECTION_TRUSTED_LIST_WARNINGS)} ──")
		tlWarnings.forEach { appendLine("  ⚠ ${render(it).shown()}") }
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
 * @param render Gives the text of the header, a role and a trust source, as in [toPlainText].
 */
private fun StringBuilder.appendCertificateChain(
	chain: List<CertificateChainLink>,
	leafRole: TrustedCertificateType,
	pad: String,
	detailed: Boolean,
	render: (LocalizableText) -> String,
) {
	if (chain.isEmpty()) return
	val entryPad = "$pad  "
	val sectionPad = "$entryPad  "
	val fieldPad = "$sectionPad  "
	appendLine("$pad${render(LocalizableText.of(MessageKey.REPORT_SECTION_CERTIFICATE_CHAIN))}:")
	for (index in chain.indices.reversed()) {
		val link = chain[index]
		val role = render(link.roleLabel(isLeaf = index == 0, isTop = index == chain.lastIndex, leafRole = leafRole))
		val trust = if (link.trustedVia.isEmpty()) {
			""
		} else {
			val sources = link.trustedVia.joinToString(", ") { render(it.displayLabel()).shown() }
			" [${render(LocalizableText.of(MessageKey.REPORT_TRUSTED_VIA, sources))}]"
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

/** This result as the report writes it: its name in English, the word of the panel's badge otherwise. */
private fun ValidationResult.reportText(): LocalizableText = LocalizableText.of(
	when (this) {
		ValidationResult.VALID -> MessageKey.REPORT_RESULT_VALID
		ValidationResult.INVALID -> MessageKey.REPORT_RESULT_INVALID
		ValidationResult.INDETERMINATE -> MessageKey.REPORT_RESULT_INDETERMINATE
		ValidationResult.NO_SIGNATURES -> MessageKey.REPORT_RESULT_NO_SIGNATURES
	},
)

/** This indication as the report writes it: its name in English, the word of the panel otherwise. */
private fun ValidationIndication.reportText(): LocalizableText = LocalizableText.of(
	when (this) {
		ValidationIndication.TOTAL_PASSED -> MessageKey.REPORT_INDICATION_TOTAL_PASSED
		ValidationIndication.TOTAL_FAILED -> MessageKey.REPORT_INDICATION_TOTAL_FAILED
		ValidationIndication.INDETERMINATE -> MessageKey.REPORT_INDICATION_INDETERMINATE
	},
)

/**
 * The timestamp type [type], an English phrase in [TimestampValidationResult.type], as a text the report
 * can translate, or as it is when it is none of those a PAdES document has.
 */
private fun timestampTypeText(type: String): LocalizableText = when (type) {
	"Signature timestamp" -> LocalizableText.of(MessageKey.REPORT_TIMESTAMP_SIGNATURE)
	"Archive timestamp" -> LocalizableText.of(MessageKey.REPORT_TIMESTAMP_ARCHIVE)
	"Document timestamp" -> LocalizableText.of(MessageKey.REPORT_TIMESTAMP_DOCUMENT)
	"Content timestamp" -> LocalizableText.of(MessageKey.REPORT_TIMESTAMP_CONTENT)
	else -> LocalizableText.Literal(type)
}

/**
 * The X.509 key usage [usage], such as `NON_REPUDIATION`, as a text the report can translate, whose English
 * is that name, or as it is when it is none of the nine RFC 5280 defines.
 */
private fun keyUsageText(usage: String): LocalizableText = when (usage) {
	"DIGITAL_SIGNATURE" -> LocalizableText.of(MessageKey.REPORT_KEY_USAGE_DIGITAL_SIGNATURE)
	"NON_REPUDIATION" -> LocalizableText.of(MessageKey.REPORT_KEY_USAGE_NON_REPUDIATION)
	"KEY_ENCIPHERMENT" -> LocalizableText.of(MessageKey.REPORT_KEY_USAGE_KEY_ENCIPHERMENT)
	"DATA_ENCIPHERMENT" -> LocalizableText.of(MessageKey.REPORT_KEY_USAGE_DATA_ENCIPHERMENT)
	"KEY_AGREEMENT" -> LocalizableText.of(MessageKey.REPORT_KEY_USAGE_KEY_AGREEMENT)
	"KEY_CERT_SIGN" -> LocalizableText.of(MessageKey.REPORT_KEY_USAGE_KEY_CERT_SIGN)
	"CRL_SIGN" -> LocalizableText.of(MessageKey.REPORT_KEY_USAGE_CRL_SIGN)
	"ENCIPHER_ONLY" -> LocalizableText.of(MessageKey.REPORT_KEY_USAGE_ENCIPHER_ONLY)
	"DECIPHER_ONLY" -> LocalizableText.of(MessageKey.REPORT_KEY_USAGE_DECIPHER_ONLY)
	else -> LocalizableText.Literal(usage)
}

/**
 * This value as the report writes it, on the line it shares with its label: see [shownInReport].
 */
private fun String.shown(): String = shownInReport(this)
