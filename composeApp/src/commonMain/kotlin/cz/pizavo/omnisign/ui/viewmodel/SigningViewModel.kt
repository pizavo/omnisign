package cz.pizavo.omnisign.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning
import cz.pizavo.omnisign.domain.repository.signingCertificateOrder
import cz.pizavo.omnisign.domain.service.Pkcs11DiagnosticSnapshot
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.domain.usecase.ListCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.LoadFileCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.UnlockTokenUseCase
import cz.pizavo.omnisign.ui.model.ErrorMessage
import cz.pizavo.omnisign.ui.model.PdfDocumentInfo
import cz.pizavo.omnisign.ui.model.RenewalJobOfferState
import cz.pizavo.omnisign.ui.model.RenewalOfferError
import cz.pizavo.omnisign.ui.model.SigningDialogState
import cz.pizavo.omnisign.ui.platform.SaveOutcome
import cz.pizavo.omnisign.ui.toast.ToastDuration
import cz.pizavo.omnisign.ui.toast.ToastMessage
import cz.pizavo.omnisign.ui.toast.ToastService
import cz.pizavo.omnisign.ui.toast.ToastText
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.signing_rescan_detected
import omnisign.composeapp.generated.resources.signing_rescan_none
import omnisign.composeapp.generated.resources.signing_show_diagnostic_info

/**
 * ViewModel driving the signing dialog.
 *
 * Orchestrates certificate discovery, form state, and the actual signing operation.
 * The dialog flow mirrors the CLI `Sign` command:
 * resolve config → discover certificates → build [SigningParameters] → invoke
 * [SignDocumentUseCase] → show the result.
 *
 * When the user checks "Add to renewal job", a [RenewalJobOfferState] is populated in
 * [pendingRenewalOffer] once the signed document is saved, whatever level it reached, so that the
 * UI layer can show a follow-up dialog for renewal job assignment.
 *
 * While the dialog is in [SigningDialogState.Ready], the ViewModel observes
 * [TokenService.discoveryRunning] and reacts to background PKCS#11 cycles triggered by PC/SC
 * reader-state events (card inserted / removed, reader plugged / unplugged).  A running cycle
 * sets [SigningDialogState.Ready.refreshing] so the UI can show a small inline indicator;
 * when the cycle ends, the certificate list is re-fetched **before** the flag is cleared, so
 * the indicator stays up until the refreshed list is in place and the empty-state banner
 * never flashes back in the gap.  The re-fetch is silent (non-prompting), keeps the
 * certificates of the tokens unlocked and the files imported in the form, which it cannot
 * list itself, and preserves selection: the current [SigningDialogState.Ready.selectedAlias]
 * is kept when the refreshed list still holds the same certificate under it, otherwise it is cleared.
 * A cycle that ends while the form is put aside for signing is caught up on once the user
 * returns to the form, by cancelling the save or aborting after a revocation warning.
 *
 * @param signDocumentUseCase Use-case for performing the signing operation.
 * @param listCertificatesUseCase Use-case for discovering available signing certificates.
 * @param unlockTokenUseCase Use-case for unlocking a PIN-protected token on demand.
 * @param loadFileCertificatesUseCase Use-case for loading certificates from a PKCS#12 file.
 * @param configRepository Repository for reading the current application configuration.
 * @param tokenService Source of [TokenService.discoveryRunning] for background-discovery
 *   observability that drives the inline indicator and the auto-refresh of the certificate list.
 *   `null` on the web target where token discovery happens server-side; the ViewModel skips the
 *   discovery-watch coroutine and the rescan/diagnostic affordances in that case.
 * @param renewalJobAssigner Shared helper for renewal job persistence and coverage checks.
 * @param toastService Application-wide toast dispatcher.  When non-null, [rescan] emits a
 *   user-visible acknowledgement toast through it (with a "Show diagnostic info" action
 *   when no PKCS#11 entries were detected).  `null` in tests / web / any context that
 *   doesn't wire the centralised toast surface — emission is silently skipped.
 * @param ioDispatcher Dispatcher for heavy background work (certificate discovery, signing) and for
 *   the check whether a renewal job covers a saved file, which reads the file system.
 */
class SigningViewModel(
	private val signDocumentUseCase: SignDocumentUseCase,
	private val listCertificatesUseCase: ListCertificatesUseCase,
	private val unlockTokenUseCase: UnlockTokenUseCase,
	private val loadFileCertificatesUseCase: LoadFileCertificatesUseCase,
	private val configRepository: ConfigRepository,
	private val tokenService: TokenService?,
	private val renewalJobAssigner: RenewalJobAssigner? = null,
	private val toastService: ToastService? = null,
	private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

	private val _state = MutableStateFlow<SigningDialogState>(SigningDialogState.Idle)

	/** Observable signing dialog state. */
	val state: StateFlow<SigningDialogState> = _state.asStateFlow()

	private val _pendingRenewalOffer = MutableStateFlow<RenewalJobOfferState?>(null)

	/**
	 * When non-null, the UI should show a renewal job assignment dialog for the
	 * successfully signed document, at any level. Populated once the signed document is saved
	 * when the user checked "Add to renewal job" in the form.
	 */
	val pendingRenewalOffer: StateFlow<RenewalJobOfferState?> = _pendingRenewalOffer.asStateFlow()

	private val _diagnosticSnapshot = MutableStateFlow<Pkcs11DiagnosticSnapshot?>(null)

	/**
	 * When non-null, the UI should show a diagnostic-info dialog populated from this snapshot.
	 *
	 * Populated by [showDiagnostic] in response to the "Show diagnostic info" affordance in
	 * the sign-dialog empty-state banner.  Cleared by [dismissDiagnostic] when the user closes
	 * the diagnostic dialog.  Independent of [state] — the user can dismiss the diagnostic
	 * dialog without affecting the sign-dialog flow.
	 */
	val diagnosticSnapshot: StateFlow<Pkcs11DiagnosticSnapshot?> = _diagnosticSnapshot.asStateFlow()

	private var currentDocument: PdfDocumentInfo? = null
	private var resolvedConfig: ResolvedConfig? = null
	private var activeProfileName: String? = null
	private var lastReadyState: SigningDialogState.Ready? = null
	private var addToRenewalJobFlag: Boolean = false
	private var cachedRenewalJobs: List<RenewalJob> = emptyList()

	/**
	 * The signed bytes and metadata produced by [sign], held in memory until the user picks a save
	 * location and [completeSave] receives the outcome. The save dialog is deliberately the *last*
	 * step — so a [SigningDialogState.RevocationWarning] is answered before any file is written, and
	 * aborting ([abortAfterRevocationWarning]) or cancelling the save ([SaveOutcome.Cancelled])
	 * discards this with nothing on disk.
	 */
	private var pendingSignature: PendingSignature? = null

	/**
	 * The signed document rebuilt from the produced bytes after a successful save, exposed for the
	 * web viewer-reload path where `loadPdfFromPath` returns `null` (no browser filesystem). Reuses
	 * the source [PdfDocumentInfo.pageCount] — PAdES signing never changes the page count. `null`
	 * until a save completes; cleared on [open] and [dismiss].
	 */
	var signedDocument: PdfDocumentInfo? = null
		private set

	/**
	 * The produced signed bytes awaiting a save destination, or `null` when no save is pending. Read
	 * by the UI to drive the platform save ([cz.pizavo.omnisign.ui.platform.saveDocument]) once the
	 * dialog reaches [SigningDialogState.AwaitingSave].
	 */
	val pendingOutputBytes: ByteArray? get() = pendingSignature?.outputBytes

	/**
	 * Last user-selected certificate from a previous dialog session.
	 *
	 * When [open] runs, its alias is restored as the initial [SigningDialogState.Ready.selectedAlias]
	 * if the freshly fetched certificate list still holds it ([aliasIn]) — saving the user a
	 * click in the common case of re-signing with the same certificate they used last time.
	 * Cleared via [updateState] writes (so manual deselection sticks) and re-set every time
	 * the user picks a certificate before the dialog dismisses.
	 */
	private var lastSelected: AvailableCertificateInfo? = null

	/**
	 * `true` while a user-initiated [rescan] is pending its follow-up cert-list refresh.
	 *
	 * The auto-refresh collector consumes this flag on the next `discoveryRunning` → `false`
	 * transition: when set, [emitRescanToast] fires a user-visible acknowledgement once the
	 * refreshed list settles.  Event-driven refreshes (PC/SC card insert / remove) leave the
	 * flag clear so background reader-state changes never surface a "rescan complete" toast.
	 *
	 * It does not gate PIN prompting: neither [open] nor [rescan] prompts for locked tokens.
	 * The per-token lock affordance ([unlockToken]) is the sole interactive PIN entry point.
	 */
	private var pendingUserRescan: Boolean = false

	/**
	 * Whether a token discovery has ended, since [sign] last put the form aside, without the form
	 * shown to take the certificate list it found, so that [returnToForm] refreshes the form's list.
	 */
	private var refreshMissed: Boolean = false

	/**
	 * The scope the dialog session runs its work in: the reading [open] starts, and the token unlocks
	 * and keystore imports its form asks for. [endSession] cancels it as [open] and [dismiss] end
	 * the session, so nothing a closed or superseded session was still doing can change the one
	 * after it.
	 */
	private var sessionScope: CoroutineScope = newSessionScope()

	/**
	 * Tokens whose unlock is still in flight: [unlockToken] asks for the PIN of each at most once at a
	 * time, so that a second click on a token's Unlock does not queue a second prompt for it.
	 */
	private val unlocking = mutableSetOf<String>()

	init {
		tokenService?.let { service ->
			viewModelScope.launch {
				service.discoveryRunning.drop(1).collect { running ->
					if (running) {
						_state.update { current ->
							if (current is SigningDialogState.Ready) current.copy(refreshing = true)
							else current
						}
					} else {
						val userRescan = pendingUserRescan
						pendingUserRescan = false
						refreshAfterDiscovery()
						if (userRescan) {
							emitRescanToast()
						}
					}
				}
			}
		}
	}

	/**
	 * Open the signing dialog for the given document.
	 *
	 * Triggers certificate discovery and config resolution in the background.
	 * The dialog transitions from [SigningDialogState.Loading] to
	 * [SigningDialogState.Ready] on success, or to [SigningDialogState.Error]
	 * on failure.
	 *
	 * The session an earlier open started ends first, as [dismiss] ends it: what it is still
	 * reading, and the token unlocks and keystore imports its form asked for, are cancelled. What
	 * this open reads is applied on the calling thread once the work on `ioDispatcher` returns, so
	 * a session that has ended cannot change the dialog, even when its discovery could not be
	 * interrupted and ran to the end. A configuration that cannot be resolved, or a level that
	 * needs the timestamping the server does not offer, is shown without waiting for the discovery.
	 *
	 * @param document Document loaded by the viewer; its bytes are forwarded to the signing
	 *   use case and its `filePath` (when present) seeds the suggested output path on the
	 *   desktop. On the web target [PdfDocumentInfo.filePath] is `null`; the dialog falls
	 *   back to deriving the suggested name from [PdfDocumentInfo.name].
	 * @param allowTimestamping Whether the server permits timestamping. When `false` and the
	 *   resolved signature level requires a timestamp (any level above B-B), the dialog refuses
	 *   to open the form and transitions to [SigningDialogState.TimestampingUnavailable] rather
	 *   than silently downgrading to B-B under the profile's name. When `false` and the resolved
	 *   level is already B-B, the form opens normally with the timestamp options hidden. Defaults
	 *   to `true` (desktop / no server gating), where the resolved level is honored as-is.
	 */
	fun open(document: PdfDocumentInfo, allowTimestamping: Boolean = true) {
		endSession()
		currentDocument = document
		signedDocument = null
		pendingSignature = null
		_state.value = SigningDialogState.Loading

		launchInSession {
			val discoveryDeferred = async(ioDispatcher) { listCertificatesUseCase(promptForLocked = false) }
			val appConfig = withContext(ioDispatcher) { configRepository.getCurrentConfig() }
			cachedRenewalJobs = appConfig.renewalJobs.values.toList()
			val activeProfile = appConfig.activeProfile
			activeProfileName = activeProfile
			val profileConfig = activeProfile?.let { appConfig.profiles[it] }

			val configResult = ResolvedConfig.resolve(
				global = appConfig.global,
				profile = profileConfig,
				operationOverrides = null,
			)

			configResult.fold(
				ifLeft = { error ->
					_state.value = SigningDialogState.Error(
						content = ErrorMessage.ConfigResolution(error.localizableText()),
					)
				},
				ifRight = { config ->
					resolvedConfig = config
					if (!allowTimestamping && config.signatureLevel != SignatureLevel.PADES_BASELINE_B) {
						_state.value = SigningDialogState.TimestampingUnavailable(
							profileName = activeProfile,
							requiredLevel = config.signatureLevel,
						)
						return@fold
					}
					discoveryDeferred.await().fold(
						ifLeft = { error ->
							_state.value = SigningDialogState.Error(
								content = ErrorMessage.Domain(error.localizableText(), error.details),
							)
						},
						ifRight = { discovery ->
							val level = config.signatureLevel
							val addSigTs = allowTimestamping && level != SignatureLevel.PADES_BASELINE_B
							val addArchTs = allowTimestamping && level == SignatureLevel.PADES_BASELINE_LTA

							val sourceName = document.filePath ?: document.name
							val restoredAlias = lastSelected?.aliasIn(discovery.certificates)
							val ready = SigningDialogState.Ready(
								certificates = discovery.certificates,
								tokenWarnings = discovery.tokenWarnings,
								lockedTokens = discovery.lockedTokens,
								selectedAlias = restoredAlias,
								hashAlgorithm = null,
								addSignatureTimestamp = addSigTs,
								addArchivalTimestamp = addArchTs,
								configHashAlgorithm = config.hashAlgorithm,
								configAddSignatureTimestamp = addSigTs,
								configAddArchivalTimestamp = addArchTs,
								configSignatureLevel = level,
								disabledHashAlgorithms = config.disabledHashAlgorithms,
								suggestedName = suggestedSaveName(sourceName, "-signed"),
								inputDirectory = document.filePath?.let { parentDirectory(it) },
							)
							lastReadyState = ready
							_state.value = ready
						},
					)
				},
			)
		}
	}

	/**
	 * Apply a field-level transformation to the current [SigningDialogState.Ready] state.
	 *
	 * Has no effect when the state is not [SigningDialogState.Ready].
	 *
	 * @param transform Function that receives the current ready state and returns the updated one.
	 */
	fun updateState(transform: (SigningDialogState.Ready) -> SigningDialogState.Ready) {
		_state.update { current ->
			if (current is SigningDialogState.Ready) {
				val transformed = transform(current)
				lastSelected = transformed.selected
				transformed
			} else {
				current
			}
		}
	}

	/**
	 * Unlock a PIN-protected token and merge its certificates into the Ready state.
	 *
	 * Prompts the user for the token PIN and, on success, merges the token's certificates that can
	 * sign, the only ones [UnlockTokenUseCase] hands on, into [SigningDialogState.Ready.certificates] in
	 * [cz.pizavo.omnisign.domain.repository.signingCertificateOrder] — re-sorting the whole
	 * list rather than appending, so a late unlock cannot strand its certificates below
	 * lower-ranked ones — and removes the token from [SigningDialogState.Ready.lockedTokens].
	 * Selection moves to the unlocked token's highest-ranked certificate. The token is recorded for
	 * each of them in [SigningDialogState.Ready.unlockedTokens], so that a refresh of the list keeps
	 * them while the token is present.
	 *
	 * On failure the token stays in [SigningDialogState.Ready.lockedTokens] so the user
	 * can retry. Any previous warning for the same token is replaced to avoid stacking
	 * duplicate messages.
	 *
	 * The result reaches only the session that asked for it: when [open] or [dismiss] ends that
	 * session first, it is dropped, even when the token's login could not be interrupted.
	 *
	 * A second request for a token whose unlock is still in flight, as from a second click on its
	 * Unlock, is ignored, so that its PIN is asked for once; another token's unlock goes ahead, its
	 * PIN asked for once the prompt shown is answered.
	 *
	 * @param tokenId Stable identifier of the token to unlock.
	 */
	fun unlockToken(tokenId: String) {
		if (_state.value !is SigningDialogState.Ready) return
		if (!unlocking.add(tokenId)) return
		launchInSession {
			withContext(ioDispatcher) { unlockTokenUseCase(tokenId) }.fold(
				ifLeft = { error ->
					_state.update { current ->
						if (current is SigningDialogState.Ready) {
							current.copy(
								tokenWarnings = current.tokenWarnings.filterNot { it.tokenId == tokenId } +
										TokenDiscoveryWarning(
											tokenId = tokenId,
											tokenName = current.lockedTokens.find { it.tokenId == tokenId }?.tokenName
												?: tokenId,
											message = error.localizableText(),
											details = error.details,
										),
							)
						} else current
					}
				},
				ifRight = { certs ->
					_state.update { current ->
						if (current is SigningDialogState.Ready) {
							val merged = (current.certificates + certs).sortedWith(signingCertificateOrder)
							current.copy(
								certificates = merged,
								lockedTokens = current.lockedTokens.filterNot { it.tokenId == tokenId },
								tokenWarnings = current.tokenWarnings.filterNot { it.tokenId == tokenId },
								unlockedTokens = current.unlockedTokens + certs.associate { it.alias to tokenId },
								selectedAlias = certs.minWithOrNull(signingCertificateOrder)?.alias
									?: current.selectedAlias,
							)
						} else current
					}
				},
			)
		}.invokeOnCompletion { unlocking -= tokenId }
	}

	/**
	 * Load certificates from a PKCS#12 file and merge them into the Ready state.
	 *
	 * Prompts the user for the file password and, on success, merges the file's certificates
	 * that can sign, the only ones [LoadFileCertificatesUseCase] hands on, into
	 * [SigningDialogState.Ready.certificates] in
	 * [cz.pizavo.omnisign.domain.repository.signingCertificateOrder], re-sorting the whole
	 * list rather than appending, and records [filePath] for each of them in
	 * [SigningDialogState.Ready.importedKeystores], so that [sign] signs from the file.
	 *
	 * A certificate already listed under the alias of one of them is dropped from the list: one
	 * imported before from this file, or from another file of the same name that holds a
	 * certificate with the same common name and serial number, as the alias names the file by its
	 * name only. Two certificates of the file have an alias each, so entries of the file under one
	 * alias hold the same certificate, and only the first is listed. The entry the list shows under
	 * an alias is then the one [sign] signs with.
	 *
	 * The best of the file's certificates, in [signingCertificateOrder], is then selected, as
	 * [unlockToken] selects the best of the token's, so that the file just imported is the one Sign
	 * signs with; a file without a certificate that can sign keeps the selection. A warning that an
	 * earlier import of [filePath] failed is replaced by the next failure's, and removed once the file
	 * is imported.
	 *
	 * The result reaches only the session that asked for it: when [open] or [dismiss] ends that
	 * session first, it is dropped.
	 *
	 * @param filePath Absolute path to the PKCS#12 (.p12 / .pfx) file.
	 */
	fun loadPkcs12File(filePath: String) {
		if (_state.value !is SigningDialogState.Ready) return
		val warningId = "file-$filePath"
		launchInSession {
			withContext(ioDispatcher) { loadFileCertificatesUseCase(filePath) }.fold(
				ifLeft = { error ->
					_state.update { current ->
						if (current is SigningDialogState.Ready) {
							current.copy(
								tokenWarnings = current.tokenWarnings.filterNot { it.tokenId == warningId } +
									TokenDiscoveryWarning(
										tokenId = warningId,
										tokenName = filePath.substringAfterLast('/').substringAfterLast('\\'),
										message = error.localizableText(),
										details = error.details,
									),
							)
						} else current
					}
				},
				ifRight = { certs ->
					_state.update { current ->
						if (current is SigningDialogState.Ready) {
							val imported = certs.distinctBy { it.alias }
							val importedAliases = imported.mapTo(HashSet()) { it.alias }
							val merged = (current.certificates.filterNot { it.alias in importedAliases } + imported)
								.sortedWith(signingCertificateOrder)
							current.copy(
								certificates = merged,
								tokenWarnings = current.tokenWarnings.filterNot { it.tokenId == warningId },
								importedKeystores = current.importedKeystores +
									imported.associate { it.alias to filePath },
								selectedAlias = imported.minWithOrNull(signingCertificateOrder)?.alias
									?: current.selectedAlias,
							)
						} else current
					}
				},
			)
		}
	}

	/**
	 * Run the signing operation, producing the signed bytes **in memory**.
	 *
	 * Transitions from [SigningDialogState.Ready] through [SigningDialogState.Signing] to either
	 * [SigningDialogState.RevocationWarning] (a signature that falls short of the effective level, or an
	 * effective level ≥ B-LT with revocation warnings) or [SigningDialogState.AwaitingSave], or to
	 * [SigningDialogState.Error] on failure. **No file is written here** — the produced bytes are held
	 * in [pendingSignature] and persisted only once the user picks a destination, after which
	 * [completeSave] finishes the flow. This ordering makes the save dialog the last step, so a
	 * revocation warning is answered *before* it opens and aborting leaves nothing on disk.
	 *
	 * A certificate imported by [loadPkcs12File] signs from its file, given as
	 * [SigningParameters.keystoreFile], which asks for the file's password again; any other is
	 * looked up among the tokens. Either way no certificate signs but the one the dialog showed, given by
	 * its fingerprint.
	 */
	fun sign() {
		val ready = _state.value as? SigningDialogState.Ready ?: return
		val document = currentDocument ?: return
		val config = resolvedConfig ?: return

		lastReadyState = ready
		refreshMissed = false
		_state.value = SigningDialogState.Signing

		viewModelScope.launch {
			withContext(ioDispatcher) {
				val selected = ready.selected
				val parameters = SigningParameters(
					inputBytes = document.data,
					inputName = document.name,
					certificateAlias = ready.selectedAlias,
					certificateFingerprint = selected?.fingerprint,
					certificateSlotId = selected?.pkcs11SlotId,
					keystoreFile = ready.selectedAlias?.let(ready.importedKeystores::get),
					hashAlgorithm = ready.hashAlgorithm ?: config.hashAlgorithm,
					signatureLevel = ready.effectiveSignatureLevel,
					reason = ready.reason.ifBlank { null },
					location = ready.location.ifBlank { null },
					contactInfo = ready.contactInfo.ifBlank { null },
					addTimestamp = ready.effectiveAddTimestamp,
					resolvedConfig = config,
					profileName = activeProfileName,
				)

				signDocumentUseCase(parameters).fold(
					ifLeft = { error ->
						_state.value = SigningDialogState.Error(
							content = ErrorMessage.Domain(error.localizableText(), error.details),
						)
					},
					ifRight = { result ->
						pendingSignature = PendingSignature(
							outputBytes = result.outputBytes,
							signatureId = result.signatureId,
							signatureLevel = result.signatureLevel,
							annotatedWarnings = result.annotatedWarnings,
							addToRenewalJob = ready.addToRenewalJob,
							addArchivalTimestamp = ready.addArchivalTimestamp,
							pageCount = document.pageCount,
						)

						val requestedLevel = ready.effectiveSignatureLevel
						val missedLevel = requestedLevel.takeIf(result::fallsShortOf)
						val lacksRevocationData =
							result.hasRevocationWarnings && requestedLevel >= SignatureLevel.PADES_BASELINE_LT

						_state.value = if (missedLevel != null || lacksRevocationData) {
							SigningDialogState.RevocationWarning(
								warnings = result.annotatedWarnings,
								signatureId = result.signatureId,
								signatureLevel = result.signatureLevel,
								missedLevel = missedLevel,
							)
						} else {
							SigningDialogState.AwaitingSave(
								suggestedName = ready.suggestedName,
								inputDirectory = ready.inputDirectory,
							)
						}
					},
				)
			}
		}
	}

	/**
	 * Finish the signing flow from the [outcome] of the platform save
	 * ([cz.pizavo.omnisign.ui.platform.saveDocument]) the UI ran with the held bytes. No-op when there
	 * is no [pendingSignature].
	 *
	 * - [SaveOutcome.Saved] — advance to [SigningDialogState.Success] and rebuild [signedDocument] from
	 *   the produced bytes so the viewer can reopen the saved document; renewal-job coverage is then
	 *   resolved against the reported path on [ioDispatcher], as it reads the file system.
	 * - [SaveOutcome.SavedNameUnknown] — the web download fallback: the file is saved but its final
	 *   name is unknown, so [signedDocument] stays `null` (the viewer keeps the current document) and
	 *   the UI surfaces a "not reopened" notice — still a success.
	 * - [SaveOutcome.Cancelled] — discard the held bytes and return to the form ([returnToForm]);
	 *   nothing was written.
	 * - [SaveOutcome.Failed] — surface a write error.
	 */
	fun completeSave(outcome: SaveOutcome) {
		val pending = pendingSignature ?: return
		when (outcome) {
			is SaveOutcome.Cancelled -> returnToForm()

			is SaveOutcome.Failed -> _state.value = SigningDialogState.Error(
				content = ErrorMessage.WriteFailed(signed = true, reason = outcome.reason),
			)

			is SaveOutcome.Saved -> {
				signedDocument = PdfDocumentInfo(
					name = outcome.path.substringAfterLast('/').substringAfterLast('\\'),
					data = pending.outputBytes,
					pageCount = pending.pageCount,
					filePath = null,
				)
				pendingSignature = null
				_state.value = SigningDialogState.Success(
					outputFile = outcome.path,
					signatureId = pending.signatureId,
					signatureLevel = pending.signatureLevel,
					warnings = pending.annotatedWarnings,
				)
				val renewalJobs = cachedRenewalJobs
				viewModelScope.launch {
					val coveringJob = withContext(ioDispatcher) {
						RenewalJobAssigner.findCoveringJob(outcome.path, renewalJobs)
					}
					addToRenewalJobFlag = pending.addToRenewalJob && coveringJob == null
					populateRenewalOfferIfNeeded(outcome.path)
				}
			}

			is SaveOutcome.SavedNameUnknown -> {
				addToRenewalJobFlag = false
				signedDocument = null
				pendingSignature = null
				_state.value = SigningDialogState.Success(
					outputFile = outcome.downloadedAs,
					signatureId = pending.signatureId,
					signatureLevel = pending.signatureLevel,
					warnings = pending.annotatedWarnings,
				)
			}
		}
	}

	/**
	 * Accept the revocation warning and advance to [SigningDialogState.AwaitingSave] so the user can
	 * pick a save location. The signed bytes remain held in [pendingSignature]; nothing has been
	 * written yet.
	 *
	 * Called when the user clicks "Continue anyway" on the revocation warning screen.
	 */
	fun acceptRevocationWarning() {
		if (_state.value !is SigningDialogState.RevocationWarning) return
		val ready = lastReadyState ?: return
		_state.value = SigningDialogState.AwaitingSave(
			suggestedName = ready.suggestedName,
			inputDirectory = ready.inputDirectory,
		)
	}

	/**
	 * Abort after a revocation warning and return to the signing form ([returnToForm]), discarding
	 * the held signed bytes. Nothing is written to disk — unlike the previous flow, the save dialog
	 * never opened, so there is no output file to leave behind.
	 *
	 * Called when the user clicks "Abort" on the revocation warning screen.
	 */
	fun abortAfterRevocationWarning() {
		returnToForm()
	}

	/**
	 * Dismiss the signing dialog and reset the state to [SigningDialogState.Idle].
	 *
	 * Ends the dialog session: what it is still doing, the reading [open] started and the token
	 * unlocks and keystore imports its form asked for, is cancelled, so none of it can bring the
	 * form back or reach the session [open] starts next.
	 *
	 * The [pendingRenewalOffer] is intentionally retained so the UI can still
	 * display the renewal job assignment dialog after the signing dialog closes.
	 */
	fun dismiss() {
		endSession()
		_state.value = SigningDialogState.Idle
		resolvedConfig = null
		activeProfileName = null
		lastReadyState = null
		pendingSignature = null
		signedDocument = null
	}

	/**
	 * End the current dialog session: cancel what it is still doing, and give the next session a
	 * new [sessionScope] for its work.
	 */
	private fun endSession() {
		sessionScope.cancel()
		sessionScope = newSessionScope()
	}

	/**
	 * A scope for the work of one dialog session: a child of the ViewModel's, so that clearing the
	 * ViewModel cancels it too, in which work that fails leaves the rest running.
	 */
	private fun newSessionScope(): CoroutineScope =
		CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext.job))

	/**
	 * Launch [block] as work of the current dialog session, so that [endSession] cancels it with the
	 * rest of the session.
	 *
	 * @return The job that runs [block].
	 */
	private fun launchInSession(block: suspend CoroutineScope.() -> Unit): Job =
		sessionScope.launch(block = block)

	/**
	 * Add the output file as a glob pattern to an existing renewal job.
	 *
	 * The offer shows the job as assigned only once the configuration is saved; otherwise it shows the
	 * [RenewalOfferError] that says why the file was not added.
	 *
	 * @param jobName Name of the existing job to assign the file to.
	 */
	fun assignToExistingJob(jobName: String) {
		val offer = _pendingRenewalOffer.value ?: return
		viewModelScope.launch {
			withContext(ioDispatcher) {
				renewalJobAssigner?.assignToExistingJob(jobName, offer.outputFile)?.fold(
					ifLeft = { error -> _pendingRenewalOffer.value = offer.copy(error = error) },
					ifRight = { name -> _pendingRenewalOffer.value = offer.copy(assignedJobName = name, error = null) },
				)
			}
		}
	}

	/**
	 * Create a new renewal job with the output file as its initial glob.
	 *
	 * The offer shows the job as assigned only once the configuration is saved; otherwise it shows the
	 * [RenewalOfferError] that says why no job was created.
	 *
	 * @param job The new [RenewalJob] to create.
	 */
	fun createAndAssignJob(job: RenewalJob) {
		val offer = _pendingRenewalOffer.value ?: return
		viewModelScope.launch {
			withContext(ioDispatcher) {
				renewalJobAssigner?.createNewJob(job)?.fold(
					ifLeft = { error -> _pendingRenewalOffer.value = offer.copy(error = error) },
					ifRight = { name -> _pendingRenewalOffer.value = offer.copy(assignedJobName = name, error = null) },
				)
			}
		}
	}

	/**
	 * Dismiss the renewal job offer dialog and clear the pending state.
	 */
	fun dismissRenewalOffer() {
		_pendingRenewalOffer.value = null
		addToRenewalJobFlag = false
	}

	/**
	 * Trigger a manual rescan of all discoverable tokens.
	 *
	 * Fire-and-forget: returns immediately while the rescan runs in the background.  Progress
	 * is reflected through [TokenService.discoveryRunning] → the dialog's inline indicator
	 * swaps in for the rescan button, and the certificate list auto-refreshes when the cycle
	 * settles.  Intended for the "Rescan tokens" affordance in the dialog header — the
	 * single use case where the user needs to force a refresh that no PC/SC event would
	 * otherwise trigger (typically a runtime PKCS#11 middleware install).
	 *
	 * The refresh is silent: a newly-detected PIN-required token surfaces as a locked entry,
	 * not a PIN prompt, and so does a token unlocked earlier that keeps its certificates
	 * private, as the rescan closes the sessions of unlocked tokens ([TokenService.rescanTokens]).
	 * Sets [pendingUserRescan] only so the auto-refresh collector emits a
	 * user-visible acknowledgement toast ([emitRescanToast]) once the cycle settles,
	 * distinguishing this explicit action from background PC/SC refreshes (which stay
	 * silent).  Unlocking a discovered token remains an explicit, per-token user action via
	 * the lock affordance ([unlockToken]).
	 *
	 * Safe to call from any [SigningDialogState] (no-op effect outside of [SigningDialogState.Ready]
	 * because the button isn't rendered there).  Where no [TokenService] is bound, as on the web,
	 * no rescan runs.
	 */
	fun rescan() {
		pendingUserRescan = true
		tokenService?.rescanTokens()
	}

	/**
	 * Load the diagnostic snapshot and populate [diagnosticSnapshot] so the UI can show
	 * the diagnostic-info dialog.
	 *
	 * Lightweight — does not run subprocess probes (those happen via `omnisign diagnose
	 * pkcs11`).  Just reports current PC/SC reader state and the candidate library list
	 * discovery would consider right now.  Safe to call multiple times; each invocation
	 * refreshes the snapshot.
	 */
	fun showDiagnostic() {
		val service = tokenService ?: return
		viewModelScope.launch {
			withContext(ioDispatcher) {
				val snapshot = runCatching { service.getDiagnosticSnapshot() }
					.getOrDefault(Pkcs11DiagnosticSnapshot.EMPTY)
				_diagnosticSnapshot.value = snapshot
			}
		}
	}

	/**
	 * Dismiss the diagnostic-info dialog by clearing [diagnosticSnapshot].
	 */
	fun dismissDiagnostic() {
		_diagnosticSnapshot.value = null
	}

	/**
	 * Compose a user-facing acknowledgement [ToastMessage] from the *current*
	 * [SigningDialogState.Ready] state and hand it to the application-wide [ToastService]
	 * so it appears at the bottom-right of whichever window is currently visible (root
	 * layout or any open dialog).  Called from the auto-refresh collector after a
	 * user-initiated rescan settles.
	 *
	 * Two shapes:
	 *  - **No PKCS#11 entries detected** (count zero) — long-duration toast with a
	 *    "Show diagnostic info" action that opens the diagnostic dialog via
	 *    [showDiagnostic].  This is the common SafeNet/Calais-mismatch case where the
	 *    rescan ran but the cert list is unchanged, so without the toast the dialog
	 *    appears inert.
	 *  - **One or more entries detected** — short-duration informational toast, no action.
	 *
	 * Silently no-ops when [toastService] is `null` (tests / web fallback / any context
	 * that doesn't wire the centralised toast surface).  When the dialog isn't in
	 * [SigningDialogState.Ready] (user dismissed mid-rescan, refresh transitioned to
	 * Error, etc.) we publish zeros so the user still gets a "rescan ran" signal at the
	 * root host instead of total silence.
	 */
	private fun emitRescanToast() {
		val service = toastService ?: return
		val ready = _state.value as? SigningDialogState.Ready
		val pkcs11CertCount = ready?.certificates
			?.count { it.tokenType == TokenType.PKCS11.name } ?: 0
		val lockedTokenCount = ready?.lockedTokens?.size ?: 0
		val total = pkcs11CertCount + lockedTokenCount
		val message = if (total == 0) ToastMessage(
			text = ToastText.Resource(Res.string.signing_rescan_none),
			actionLabel = ToastText.Resource(Res.string.signing_show_diagnostic_info),
			onAction = ::showDiagnostic,
			duration = ToastDuration.Long,
		) else ToastMessage(
			text = ToastText.Plural(Res.plurals.signing_rescan_detected, total, listOf(total)),
			duration = ToastDuration.Short,
		)
		service.show(message)
	}

	/**
	 * Return to the form [sign] put aside, [lastReadyState], discarding the held signature, or end
	 * in [SigningDialogState.Idle] when there is no form to return to.
	 *
	 * A token discovery that ended while the form was put aside could not refresh its certificate
	 * list ([refreshMissed]), so the list is refreshed now, with the refresh indicator up until the
	 * refreshed list is in place, unless another discovery is running, whose end refreshes it. The
	 * indicator shows whether a discovery is running now, not whether one was when the user signed.
	 * The refresh runs in the dialog session, so that [dismiss] and [open] drop it.
	 */
	private fun returnToForm() {
		pendingSignature = null
		val running = tokenService?.discoveryRunning?.value == true
		val form = lastReadyState?.copy(refreshing = running || refreshMissed)
		_state.value = form ?: SigningDialogState.Idle
		if (form != null && refreshMissed && !running) launchInSession { refreshAfterDiscovery() }
	}

	/**
	 * Refresh the certificate list of the form shown ([refreshCertificatesIfReady]), then take down
	 * the refresh indicator, which stays up until the refreshed list is in place.
	 */
	private suspend fun refreshAfterDiscovery() {
		refreshCertificatesIfReady()
		_state.update { current ->
			if (current is SigningDialogState.Ready) current.copy(refreshing = false)
			else current
		}
	}

	/**
	 * Re-fetch the certificate list and merge it into the current [SigningDialogState.Ready]
	 * state, preserving [SigningDialogState.Ready.selectedAlias] when the refreshed list still holds the
	 * same certificate under it (otherwise clearing it, so that the user chooses again and does not sign
	 * with another certificate that has taken over the alias).
	 *
	 * The refresh does not log in, so it lists a token unlocked with [unlockToken] as locked again
	 * once the session the unlock opened has closed (until then it lists that session's certificates),
	 * and it knows nothing of the files imported with [loadPkcs12File]. Their certificates therefore
	 * stay listed, in place of any the refresh lists under the same alias, as on import: an imported
	 * one until the dialog is closed, and an unlocked token's while the refresh lists the token as
	 * locked, which then keeps it out of [SigningDialogState.Ready.lockedTokens]. A token the refresh
	 * no longer lists as locked, as when its card is removed or its certificates can now be listed
	 * without unlocking it, is no longer treated as unlocked, and the refresh's listing is shown. The
	 * list is sorted again in [signingCertificateOrder].
	 *
	 * Called, through [refreshAfterDiscovery], from the [tokenService] `discoveryRunning` collector
	 * on every transition back to `false`, which corresponds to a PKCS#11 rediscovery cycle finishing
	 * (startup warmup, invalidator-launched rediscovery after a PC/SC reader-state event, or a
	 * user-triggered [rescan]), and from [returnToForm] for a cycle that finished while the form was
	 * put aside for signing.
	 *
	 * Always silent (`promptForLocked = false`): a PIN-required token surfaces as a locked
	 * entry in [SigningDialogState.Ready.lockedTokens], never an unsolicited PIN dialog —
	 * regardless of whether this refresh was triggered by a background event or a manual
	 * [rescan].  Unlocking a token is an explicit, per-token user action via [unlockToken],
	 * the sole interactive PIN entry point in the dialog.
	 *
	 * Skipped when the dialog is not in [SigningDialogState.Ready] (Signing, Success,
	 * RevocationWarning, Error, Idle), as a refresh has nothing to update while the user is
	 * mid-signing or seeing a result, and so is a listing that arrives once the form is no longer
	 * shown; either is recorded in [refreshMissed], so that [returnToForm] refreshes the form the
	 * user returns to. Also skipped on use-case failure; the existing state is retained. The
	 * listing is merged once its background work has returned, so the result of a refresh that
	 * [endSession] cancelled is dropped.
	 */
	private suspend fun refreshCertificatesIfReady() {
		if (_state.value !is SigningDialogState.Ready) {
			refreshMissed = true
			return
		}
		val discovery = withContext(ioDispatcher) {
			listCertificatesUseCase(promptForLocked = false).getOrNull()
		} ?: return
		val shown = _state.updateAndGet { current ->
			if (current is SigningDialogState.Ready) {
				val stillLocked = discovery.lockedTokens.mapTo(HashSet()) { it.tokenId }
				val unlocked = current.unlockedTokens.filterValues { it in stillLocked }
				val kept = current.certificates.filter {
					it.alias in unlocked || it.alias in current.importedKeystores
				}
				val keptAliases = kept.mapTo(HashSet()) { it.alias }
				val certificates = (discovery.certificates.filterNot { it.alias in keptAliases } + kept)
					.sortedWith(signingCertificateOrder)
				current.copy(
					certificates = certificates,
					tokenWarnings = discovery.tokenWarnings,
					lockedTokens = discovery.lockedTokens.filterNot { it.tokenId in unlocked.values },
					unlockedTokens = unlocked,
					selectedAlias = current.selected?.aliasIn(certificates),
				)
			} else current
		}
		if (shown !is SigningDialogState.Ready) refreshMissed = true
	}

	/** The certificate selected in the form, or `null` when there is none. */
	private val SigningDialogState.Ready.selected: AvailableCertificateInfo?
		get() = certificates.firstOrNull { it.alias == selectedAlias }

	/**
	 * The alias of this certificate when [certificates] hold it, and `null` when they do not, or when another
	 * certificate has its alias now. In the web app, which is told no fingerprints, the alias alone decides.
	 */
	private fun AvailableCertificateInfo.aliasIn(certificates: List<AvailableCertificateInfo>): String? =
		alias.takeIf { certificates.any { it.alias == alias && it.fingerprint == fingerprint } }

	/**
	 * Populate [_pendingRenewalOffer] when the user opted in to renewal job assignment and no
	 * existing job already covers the saved path.
	 *
	 * Deliberately not restricted to B-LTA output. A document that stops short of B-LTA is the one
	 * that most needs watching: it still owes a preservation step, and the chance to take that step
	 * expires with the signing certificate rather than with a timestamp, so nothing can recover it
	 * afterwards. A B-LTA document only owes re-timestamping, whose deadline is recoverable — it is
	 * the safer of the two to leave unwatched, not the more urgent.
	 *
	 * The offer is built on [ioDispatcher], since finding a job that covers the path reads the file
	 * system.
	 */
	private suspend fun populateRenewalOfferIfNeeded(outputFile: String) {
		if (!addToRenewalJobFlag || renewalJobAssigner == null) return
		val offer = withContext(ioDispatcher) { renewalJobAssigner.buildOfferState(outputFile) }
		_pendingRenewalOffer.value = offer
	}

	/**
	 * Signed bytes produced by [sign] plus the metadata [completeSave] needs to finish the operation
	 * once the user picks a save destination. Held in memory between the two steps and discarded on
	 * [abortAfterRevocationWarning] or a [SaveOutcome.Cancelled] save, so a cancelled flow writes
	 * nothing.
	 *
	 * @property pageCount Source-document page count, reused for the web [signedDocument] reload
	 *   because PAdES signing never changes the number of pages.
	 */
	private class PendingSignature(
		val outputBytes: ByteArray,
		val signatureId: String,
		val signatureLevel: String,
		val annotatedWarnings: List<AnnotatedWarning>,
		val addToRenewalJob: Boolean,
		val addArchivalTimestamp: Boolean,
		val pageCount: Int,
	)

	companion object {
		/**
		 * Derive a default save-dialog file-name stem from a source path or name.
		 *
		 * Strips any directory and extension and appends [suffix] — e.g. `/docs/contract.pdf`
		 * with `-signed` yields `contract-signed`. The save dialog appends the extension.
		 *
		 * @param inputPathOrName Source document path or bare file name.
		 * @param suffix Suffix to append to the stem (e.g. "-signed").
		 * @return The suggested file-name stem, without a directory or extension.
		 */
		internal fun suggestedSaveName(inputPathOrName: String, suffix: String): String {
			val fileName = inputPathOrName.substringAfterLast('/').substringAfterLast('\\')
			val lastDot = fileName.lastIndexOf('.')
			val stem = if (lastDot > 0) fileName.substring(0, lastDot) else fileName
			return "$stem$suffix"
		}

		/**
		 * Return the directory component of [path], or `null` when it has none.
		 *
		 * @param path A file path using `/` or `\` separators.
		 * @return The parent directory, or `null` when [path] is a bare file name.
		 */
		internal fun parentDirectory(path: String): String? {
			val separator = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
			return if (separator > 0) path.substring(0, separator) else null
		}
	}
}

