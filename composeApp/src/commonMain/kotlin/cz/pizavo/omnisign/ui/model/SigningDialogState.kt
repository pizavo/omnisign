package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.LockedTokenInfo
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning

/**
 * UI state for the signing dialog.
 *
 * Modeled as a sealed interface so that the Compose layer can pattern-match
 * on the current phase and render the appropriate content.
 */
sealed interface SigningDialogState {

	/**
	 * The dialog is closed or not yet opened.
	 */
	data object Idle : SigningDialogState

	/**
	 * Certificates are being discovered from available token sources.
	 */
	data object Loading : SigningDialogState

	/**
	 * Signing is blocked before the form opens because the resolved configuration mandates a
	 * signature level that embeds an RFC 3161 timestamp (any level above
	 * [SignatureLevel.PADES_BASELINE_B]), but the server holding the signing identity has its
	 * timestamping operation disabled.
	 *
	 * Reached from [cz.pizavo.omnisign.ui.viewmodel.SigningViewModel.open] when its
	 * `allowTimestamping` flag is `false` (the server omits `TIMESTAMP` from its capabilities)
	 * and the resolved [requiredLevel] is not [SignatureLevel.PADES_BASELINE_B]. Signing here
	 * would silently downgrade to B-B, dropping the timestamp the profile requires — so the
	 * dialog refuses rather than emit a weaker signature under the profile's name. The user must
	 * select a profile whose level the server can satisfy, or ask the administrator to enable
	 * timestamping.
	 *
	 * Mirrors the server-side `TIMESTAMP_NOT_ALLOWED` guard so the same policy holds whether the
	 * client pre-checks it or a request reaches the server directly.
	 *
	 * @property profileName Name of the active profile that mandates [requiredLevel], or `null`
	 *   when the level comes from the global default rather than a named profile.
	 * @property requiredLevel The resolved signature level that requires a timestamp.
	 */
	data class TimestampingUnavailable(
		val profileName: String?,
		val requiredLevel: SignatureLevel,
	) : SigningDialogState

	/**
	 * Certificates have been loaded and the signing form is ready for user input.
	 *
	 * @property certificates Available signing certificates.
	 * @property tokenWarnings Per-token warnings encountered during discovery.
	 * @property lockedTokens Tokens that require a PIN to list certificates.
	 * @property selectedAlias Currently selected certificate alias, or `null` when no certificate has been selected yet.
	 * @property importedKeystores The PKCS#12 file each certificate imported through
	 *   [cz.pizavo.omnisign.ui.viewmodel.SigningViewModel.loadPkcs12File] came from, keyed by its alias, so
	 *   that signing with one of them signs from its file rather than searching the tokens.
	 * @property unlockedTokens The token each certificate listed by unlocking it through
	 *   [cz.pizavo.omnisign.ui.viewmodel.SigningViewModel.unlockToken] came from, keyed by its alias, so that
	 *   a refresh of the list, which lists the token as locked again, keeps its certificates while the token
	 *   is present.
	 * @property hashAlgorithm Hash algorithm override, or `null` to use the resolved config default.
	 * @property addSignatureTimestamp Whether to include a signature timestamp and revocation data (B-LT),
	 *   or the signature timestamp alone while a B-T level of the configuration is kept (see
	 *   [effectiveSignatureLevel]).
	 * @property addArchivalTimestamp Whether to include an archival document timestamp (B-LTA).
	 * @property reason Reason for signing.
	 * @property location Location of signing.
	 * @property contactInfo Contact information of the signer.
	 * @property suggestedName Default file-name stem (no extension) for the save dialog, e.g. `contract-signed`.
	 * @property inputDirectory Source-document directory used as the save dialog's initial location; `null` on the web target.
	 * @property configHashAlgorithm Default hash algorithm from the resolved configuration.
	 * @property configAddSignatureTimestamp Whether the resolved config enables signature timestamps.
	 * @property configAddArchivalTimestamp Whether the resolved config enables archival timestamps.
	 * @property configSignatureLevel The signature level of the resolved configuration, which
	 *   [effectiveSignatureLevel] keeps while both checkboxes are as [configAddSignatureTimestamp]
	 *   and [configAddArchivalTimestamp] set them, or `null` when the checkboxes alone decide.
	 * @property disabledHashAlgorithms Hash algorithms that are disabled in the current config.
	 * @property addToRenewalJob Whether to offer adding the output file to a renewal job once it is saved, at any
	 *   signature level.
	 * @property refreshing `true` while a background PKCS#11 discovery cycle is in flight after the
	 *   dialog has already opened — typically triggered by a PC/SC reader-state event (card inserted /
	 *   removed, reader plugged / unplugged) — and until the certificate list is re-fetched after it,
	 *   which on returning to the form from signing catches up on a cycle that ended meanwhile. The UI
	 *   binds a small inline indicator to this flag. The re-fetched list keeps the certificates of
	 *   [importedKeystores] and of the [unlockedTokens] still present, and the current [selectedAlias]
	 *   when the same certificate is still listed under it.
	 */
	data class Ready(
		val certificates: List<AvailableCertificateInfo> = emptyList(),
		val tokenWarnings: List<TokenDiscoveryWarning> = emptyList(),
		val lockedTokens: List<LockedTokenInfo> = emptyList(),
		val selectedAlias: String? = null,
		val importedKeystores: Map<String, String> = emptyMap(),
		val unlockedTokens: Map<String, String> = emptyMap(),
		val hashAlgorithm: HashAlgorithm? = null,
		val addSignatureTimestamp: Boolean = true,
		val addArchivalTimestamp: Boolean = false,
		val reason: String = "",
		val location: String = "",
		val contactInfo: String = "",
		val suggestedName: String = "",
		val inputDirectory: String? = null,
		val configHashAlgorithm: HashAlgorithm = HashAlgorithm.SHA256,
		val configAddSignatureTimestamp: Boolean = false,
		val configAddArchivalTimestamp: Boolean = false,
		val configSignatureLevel: SignatureLevel? = null,
		val disabledHashAlgorithms: Set<HashAlgorithm> = emptySet(),
		val addToRenewalJob: Boolean = false,
		val refreshing: Boolean = false,
	) : SigningDialogState {

		/**
		 * The PAdES [SignatureLevel] the signature is made at.
		 *
		 * While both checkboxes are as the configuration set them, this is [configSignatureLevel],
		 * so that a B-T level, which ticks the signature timestamp as B-LT does, is signed at B-T
		 * rather than at the level the checkbox alone would give. Otherwise, or without a
		 * [configSignatureLevel], the checkboxes decide:
		 *
		 * - Both timestamps → B-LTA
		 * - Signature timestamp only → B-LT
		 * - Neither → B-B
		 */
		val effectiveSignatureLevel: SignatureLevel
			get() = configSignatureLevel?.takeIf {
				addSignatureTimestamp == configAddSignatureTimestamp &&
						addArchivalTimestamp == configAddArchivalTimestamp
			} ?: when {
				addArchivalTimestamp -> SignatureLevel.PADES_BASELINE_LTA
				addSignatureTimestamp -> SignatureLevel.PADES_BASELINE_LT
				else -> SignatureLevel.PADES_BASELINE_B
			}

		/**
		 * Whether the signing operation should include an RFC 3161 timestamp.
		 *
		 * True when any timestamp checkbox is checked.
		 */
		val effectiveAddTimestamp: Boolean
			get() = addSignatureTimestamp || addArchivalTimestamp
	}

	/**
	 * A signing operation is in progress.
	 */
	data object Signing : SigningDialogState

	/**
	 * Signing produced the signed bytes (held in the ViewModel) and the UI must now prompt for a
	 * save location. Reached after [Signing] when there is no revocation warning, or after the user
	 * accepts a [RevocationWarning].
	 *
	 * No file has been written yet: the save dialog is the final step, so cancelling it discards the
	 * signed bytes and returns to [Ready] without anything landing on disk. This is what lets the
	 * revocation warning be answered *before* the save dialog opens.
	 *
	 * @property suggestedName Default file-name stem for the save dialog (no extension).
	 * @property inputDirectory Source-document directory used to seed the save dialog; `null` on web.
	 */
	data class AwaitingSave(
		val suggestedName: String,
		val inputDirectory: String?,
	) : SigningDialogState

	/**
	 * Signing produced a document, but its signature is below the level asked for or of an unknown one,
	 * or revocation data could not be obtained.
	 *
	 * Shown when the signature falls short of the effective level, whichever that is, and when that level
	 * is ≥ B-LT and the signing result contains revocation-related warnings. Nothing has been written yet:
	 * the user can abort (discard the signed bytes, back to the form) or continue, which advances to
	 * [AwaitingSave] to pick a save location.
	 *
	 * @property warnings Annotated warning summaries with affected certificate IDs.
	 * @property signatureId Identifier of the created signature.
	 * @property signatureLevel PAdES level of the created signature, or
	 *   [cz.pizavo.omnisign.domain.model.result.SigningResult.UNKNOWN_LEVEL].
	 * @property missedLevel The level asked for when the signature does not reach it or may not, which the
	 *   dialog then names beside [signatureLevel], or `null` when the signature has the level asked for.
	 */
	data class RevocationWarning(
		val warnings: List<AnnotatedWarning>,
		val signatureId: String,
		val signatureLevel: String,
		val missedLevel: SignatureLevel? = null,
	) : SigningDialogState

	/**
	 * Signing completed successfully.
	 *
	 * @property outputFile Path to the signed output file.
	 * @property signatureId Identifier of the created signature.
	 * @property signatureLevel PAdES level of the created signature, or
	 *   [cz.pizavo.omnisign.domain.model.result.SigningResult.UNKNOWN_LEVEL].
	 * @property warnings Annotated warnings produced during signing.
	 */
	data class Success(
		val outputFile: String,
		val signatureId: String,
		val signatureLevel: String,
		val warnings: List<AnnotatedWarning> = emptyList(),
	) : SigningDialogState

	/**
	 * Signing or certificate loading failed.
	 *
	 * @property content Locale-agnostic error data the UI resolves to display text.
	 */
	data class Error(val content: ErrorMessage) : SigningDialogState
}
