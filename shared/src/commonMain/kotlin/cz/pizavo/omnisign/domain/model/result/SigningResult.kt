package cz.pizavo.omnisign.domain.model.result

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey

/**
 * Result of a signing operation.
 *
 * Carries the signed document as in-memory bytes so the same result shape works for the
 * JVM in-process signer and for the web target (whose `RemoteSigningRepository` reads the
 * bytes straight from the `application/pdf` response body). Callers that ultimately want
 * the file on disk write [outputBytes] themselves at the boundary (CLI Sign command,
 * desktop "Save signed PDF" picker).
 *
 * @property outputBytes Raw signed PDF bytes.
 * @property outputName File name to surface to the user when persisting the result (used by
 *   the CLI as the on-disk file name and by the desktop "Save As" dialog as the suggested
 *   name).
 * @property signatureId The identifier DSS gives the created signature (`S-…`), under which a
 *   validation report of the signed document lists it, read back out of the produced bytes. Only
 *   when the signature cannot be read back does an identifier made of the document's name and the
 *   time stand in for it.
 * @property signatureLevel Name of the PAdES level the created signature **reached** (e.g.
 *   `PADES_BASELINE_B`), read back out of the produced bytes rather than echoed from the request, so
 *   that a B-LT request whose revocation data could not be embedded is reported as the B-T it is.
 *   The signatures the document carried before do not count, whatever their level. [UNKNOWN_LEVEL]
 *   when the level could not be established, because the document cannot be re-parsed or the signature
 *   has none of the four PAdES baseline levels: the level asked for is never claimed on trust.
 *   [achievedLevel] is the same, typed.
 * @property annotatedWarnings Warnings enriched with affected entity IDs for tooltip display. When the
 *   signature is below the level asked for, or its level is not known, the first says so, and why
 *   ([levelShortfall]).
 * @property rawWarnings Original, unsanitized warning strings from DSS for verbose / JSON output.
 * @property hasRevocationWarnings Whether any warnings relate to missing or failed revocation data, or
 *   the signature is below the level asked for or of an unknown level, so that a caller should ask the
 *   user before the document is saved. Older web apps know of a shortfall by this flag alone.
 */
data class SigningResult(
	val outputBytes: ByteArray,
	val outputName: String,
	val signatureId: String,
	val signatureLevel: String,
	val annotatedWarnings: List<AnnotatedWarning> = emptyList(),
	val rawWarnings: List<String> = emptyList(),
	val hasRevocationWarnings: Boolean = false,
) {
	/**
	 * Plain-text English warning summaries derived from [annotatedWarnings] for backward-compatible
	 * consumers (CLI, JSON). Frontends that localize render [annotatedWarnings] directly instead.
	 */
	val warnings: List<String>
		get() = annotatedWarnings.map { it.summary.english() }

	/** The level the signature reached, or `null` when [signatureLevel] names none and the level is thus not known. */
	val achievedLevel: SignatureLevel?
		get() = SignatureLevel.entries.find { it.name == signatureLevel }

	/**
	 * The message among [annotatedWarnings] that says that the signature is below the level asked for, or
	 * that its level is not known, and why, or `null` when there is none. [fallsShortOf] tells whether it
	 * is, whether or not a message came along: a server older than the message sends none.
	 */
	val levelShortfall: LocalizableText?
		get() = annotatedWarnings.map { it.summary }
			.firstOrNull { (it as? LocalizableText.Keyed)?.key in LEVEL_SHORTFALL_KEYS }

	/**
	 * Whether the signature is below the [requested] level, or may be, as the level it reached is not
	 * known. A caller must then not present the document as one signed at that level.
	 */
	fun fallsShortOf(requested: SignatureLevel): Boolean = achievedLevel?.let { it < requested } ?: true

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is SigningResult) return false
		return outputName == other.outputName &&
			outputBytes.contentEquals(other.outputBytes) &&
			signatureId == other.signatureId &&
			signatureLevel == other.signatureLevel &&
			annotatedWarnings == other.annotatedWarnings &&
			rawWarnings == other.rawWarnings &&
			hasRevocationWarnings == other.hasRevocationWarnings
	}

	override fun hashCode(): Int {
		var result = outputBytes.contentHashCode()
		result = 31 * result + outputName.hashCode()
		result = 31 * result + signatureId.hashCode()
		result = 31 * result + signatureLevel.hashCode()
		result = 31 * result + annotatedWarnings.hashCode()
		result = 31 * result + rawWarnings.hashCode()
		result = 31 * result + hasRevocationWarnings.hashCode()
		return result
	}

	companion object {
		/** The [signatureLevel] of a signature whose level could not be read back from the signed document. */
		const val UNKNOWN_LEVEL = "UNKNOWN"

		private val LEVEL_SHORTFALL_KEYS = setOf(
			MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING,
			MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED,
			MessageKey.WARNING_LEVEL_TIMESTAMP_MISSING,
			MessageKey.WARNING_LEVEL_UNCONFIRMED,
		)
	}
}

