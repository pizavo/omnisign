package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.SigningResult

/**
 * UI state for the timestamp / extension dialog.
 *
 * Modeled as a sealed interface so that the Compose layer can pattern-match
 * on the current phase and render the appropriate content.
 */
sealed interface TimestampDialogState {

	/**
	 * The dialog is closed or not yet opened.
	 */
	data object Idle : TimestampDialogState

	/**
	 * The dialog is open and reading the document's current level, which decides the options
	 * [Ready] offers. Brief on the desktop, which usually inspected the document when it was
	 * loaded; on the web this is where the document is sent to the server to be inspected.
	 */
	data object Inspecting : TimestampDialogState

	/**
	 * The extension form is ready for user input.
	 *
	 * @property timestampType The selected timestamp operation type.
	 * @property currentLevel The document's current PAdES level, used to label each option by the
	 *   change it performs rather than by its target level name.
	 * @property unavailableTypes Timestamp types omitted from the dropdown because they do not
	 *   apply at [currentLevel] (e.g. once the document has a document timestamp, extending back to
	 *   B-LT would be a level degradation DSS rejects, so [TimestampType.SIGNATURE_TIMESTAMP] is not
	 *   offered). The option the dialog opens on, [timestampType], is never one of them.
	 * @property suggestedName Default file-name stem (no extension) for the save dialog, e.g. `contract-extended`.
	 * @property inputDirectory Source-document directory used as the save dialog's initial location; `null` on the web target.
	 * @property addToRenewalJob Whether to offer adding the output file to a renewal job once it is saved, at any
	 *   signature level.
	 * @property ltMaterialUsable Whether the long-term validation material the document already
	 *   carries can be used. When `false` the document is at [currentLevel] in form only — its
	 *   revocation data is there but no validator will accept it, and the signing certificate has
	 *   expired, so no replacement can be obtained. The dialog states that rather than proposing a
	 *   remedy that does not exist.
	 */
	data class Ready(
		val timestampType: TimestampType = TimestampType.ARCHIVAL_TIMESTAMP,
		val currentLevel: SignatureLevel = SignatureLevel.PADES_BASELINE_B,
		val unavailableTypes: Set<TimestampType> = emptySet(),
		val suggestedName: String = "",
		val inputDirectory: String? = null,
		val addToRenewalJob: Boolean = false,
		val ltMaterialUsable: Boolean = true,
	) : TimestampDialogState

	/**
	 * An extension operation is in progress.
	 */
	data object Extending : TimestampDialogState

	/**
	 * Extension produced the extended bytes (held in the ViewModel) and the UI must now prompt for a
	 * save location. Reached after a successful extension, or after the user continues past a
	 * [RevocationWarning] (which re-runs the extension at B-T).
	 *
	 * No file has been written yet: the save dialog is the last step, so cancelling it discards the
	 * extended bytes and returns to [Ready] with nothing on disk.
	 *
	 * @property suggestedName Default file-name stem for the save dialog (no extension).
	 * @property inputDirectory Source-document directory used to seed the save dialog; `null` on web.
	 */
	data class AwaitingSave(
		val suggestedName: String,
		val inputDirectory: String?,
	) : TimestampDialogState

	/**
	 * The extension could not obtain the revocation data the requested level needs, or did not reach that
	 * level for another reason, so the user has to decide how to proceed. Reached in two distinct ways,
	 * told apart by [outputHeld]:
	 *
	 * - **The extension failed outright** ([outputHeld] `false`) — DSS could not reach the CRL/OCSP
	 *   endpoints at all and threw, so no bytes exist. Continuing re-runs the extension at B-T.
	 *   Only reachable for a document below B-T: for one at B-T or above, an [Error] is shown instead,
	 *   as continuing at B-T would add only another timestamp to it, or lower the level of one that
	 *   already contains LT-level data.
	 * - **The extension produced a document that is not what was asked for** ([outputHeld] `true`) — it
	 *   is below its target level ([missedLevel]), or it lacks usable revocation data for a certificate
	 *   though its level reads as reached. The bytes exist and are held in the ViewModel. Continuing saves
	 *   them as they are; nothing is re-run.
	 *
	 * @property warnings Warnings of the extension, each resolved to display text by the UI, with the
	 *   certificates it concerns, which the UI lists when its count of them is clicked. For a document
	 *   below its level the first says so, and why. When the extension failed outright, the error alone.
	 * @property details Optional detailed error information from DSS, shown without the internal
	 *   identifiers DSS writes into it.
	 * @property outputHeld Whether extended bytes are already held, which decides both the
	 *   explanation shown and what continuing does.
	 * @property missedLevel The level asked for when the document does not reach it or may not, which the
	 *   dialog then names beside [reachedLevel]; `null` when only revocation data is missing.
	 * @property reachedLevel Name of the level the document reached instead of [missedLevel], or
	 *   [SigningResult.UNKNOWN_LEVEL] when it is not known.
	 */
	data class RevocationWarning(
		val warnings: List<AnnotatedWarning>,
		val details: String? = null,
		val outputHeld: Boolean = false,
		val missedLevel: SignatureLevel? = null,
		val reachedLevel: String = SigningResult.UNKNOWN_LEVEL,
	) : TimestampDialogState

	/**
	 * The extension succeeded and the document keeps its level, but the revocation data it was meant
	 * to refresh could not be improved on: the issuer has published nothing newer than the signature,
	 * so the operation embedded nothing the document did not already carry.
	 *
	 * Reached only by such a refresh, an extension to B-LT of a document that already carries long-term
	 * validation material. An extension that adds a timestamp or the document's first revocation data
	 * has gained something, however old that data is, so it goes straight to [AwaitingSave], and its
	 * [Success] lists the same warning.
	 *
	 * Shown *before* the save prompt rather than as a warning after it, because it changes what the
	 * user should do next rather than merely describing what happened. Repeating the extension now
	 * will achieve exactly as little, and [warnings] carries the time after which it will not — the
	 * issuer's own `nextUpdate` promise. Continuing saves the held bytes; aborting discards them and
	 * returns to the form, having written nothing.
	 *
	 * @property warnings The extension's warnings, each resolved to display text by the UI, with the
	 *   certificates it concerns, which the UI lists when its count of them is clicked. Includes the
	 *   fresh-revocation warning naming the time newer data is guaranteed by.
	 */
	data class RevocationNotRefreshed(
		val warnings: List<AnnotatedWarning>,
	) : TimestampDialogState

	/**
	 * Extension completed successfully.
	 *
	 * @property outputFile Path to the extended output file.
	 * @property newLevel Name of the new PAdES level, or [SigningResult.UNKNOWN_LEVEL] when the user saved a
	 *   document whose level is not known.
	 * @property warnings Annotated warnings produced during extension.
	 */
	data class Success(
		val outputFile: String,
		val newLevel: String,
		val warnings: List<AnnotatedWarning> = emptyList(),
	) : TimestampDialogState

	/**
	 * Extension failed.
	 *
	 * @property content Locale-agnostic error data the UI resolves to display text.
	 */
	data class Error(val content: ErrorMessage) : TimestampDialogState
}
