package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.trust.TrustedListRefreshFailure
import cz.pizavo.omnisign.domain.port.ConfigArchivePort
import cz.pizavo.omnisign.domain.port.PolicyAlgorithmDatesPort
import cz.pizavo.omnisign.domain.port.RenewalActivityProbe
import cz.pizavo.omnisign.domain.port.RenewalRunRecordStore
import cz.pizavo.omnisign.domain.port.SchedulerPort
import cz.pizavo.omnisign.domain.port.TrustedListCompilerPort
import cz.pizavo.omnisign.domain.port.TrustedListRefreshPort
import cz.pizavo.omnisign.domain.repository.CapabilitiesRepository
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.domain.usecase.*
import cz.pizavo.omnisign.lumo.components.*
import cz.pizavo.omnisign.ui.branding.LocalOrganizationName
import cz.pizavo.omnisign.ui.branding.LocalServerOrganizationName
import cz.pizavo.omnisign.ui.branding.brandedTitle
import cz.pizavo.omnisign.ui.model.*
import cz.pizavo.omnisign.ui.platform.*
import cz.pizavo.omnisign.ui.toast.LocalToastService
import cz.pizavo.omnisign.ui.toast.ToastDuration
import cz.pizavo.omnisign.ui.toast.ToastHost
import cz.pizavo.omnisign.ui.toast.ToastMessage
import cz.pizavo.omnisign.ui.toast.ToastService
import cz.pizavo.omnisign.ui.toast.ToastText
import cz.pizavo.omnisign.ui.viewmodel.*
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import io.github.vinceglb.filekit.name
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import org.koin.core.error.NoDefinitionFoundException
import org.koin.mp.KoinPlatform

/**
 * Root shell composable that implements the IntelliJ "Island" layout.
 *
 * The layout consists of:
 * - A seamless [IslandToolbar] at the top.
 * - A left [IslandSideBar] with icon buttons that toggle an [IslandSidePanel].
 * - A central [IslandContentCard] occupying the remaining space.
 * - A right [IslandSideBar] + [IslandSidePanel] pair mirroring the left side.
 *
 * Panel visibility is managed with local `remember` state — one nullable
 * [SidePanel] per side. Clicking an already-active icon collapses the panel;
 * clicking a different icon on the same side switches to that panel.
 *
 * The toolbar's folder icon triggers a platform file picker. The selected
 * PDF is rendered inside the central content card via [PdfViewerContent].
 *
 * Every ViewModel the shell uses is taken from the current `LocalViewModelStoreOwner`, the
 * Koin-backed ones through [koinViewModelOrNull], so the store that [App][cz.pizavo.omnisign.App]
 * provides decides how long they live.
 *
 * The profiles panel reloads whenever the settings dialog closes, so a profile being edited shows
 * the global signature level as Settings or an imported configuration left it. The Signature panel
 * then finds out again which trusted lists a validation has to wait for, and it does so too when a
 * profile is saved or removed and when another one is selected.
 *
 * Links opened in the shell and its dialogs go through a [FailureReportingUriHandler] around the
 * [LocalUriHandler] the caller provides, so a link the platform cannot open is named in a toast
 * instead of the failure closing the window.
 *
 * @param isDarkTheme Whether a dark theme is currently active.
 * @param onToggleTheme Toggles the theme and persists the choice, returning whether it was saved. When it was
 *   not, a toast says that the choice lasts only until the app closes.
 * @param languageTag The active UI language tag (`null` = system default), threaded to the settings
 *   dialog's Language & Region panel. Threaded separately from the persisted config, like the theme.
 * @param dateFormat The active UI date format, threaded to the Language & Region panel.
 * @param onLanguageChange Applies the chosen language tag (`null` = system default) live as a preview
 *   only — it does not persist. The dialog commits it via [onPersistLocale] when Save is clicked, or
 *   on cancel reverts it through this same callback to the one last committed.
 * @param onFormatChange Applies the chosen date format live as a preview only, like [onLanguageChange].
 * @param onPersistLocale Persists the given language tag and date format. Invoked when the user
 *   clicks Save in the settings dialog with a language or date format other than the one last
 *   committed, before the other settings are saved and whether or not that then succeeds, so a
 *   previewed language/format reverts on cancel unless Save was clicked. A Save that changes neither
 *   writes neither, so a date format the CLI saved meanwhile is kept. Returns whether both were saved,
 *   and a toast tells as for [onToggleTheme] when they were not.
 * @param onLogout Sign-out action for the toolbar, forwarded to [IslandToolbar]. `null` (desktop, or
 *   web with auth disabled) hides the sign-out button; the web target passes a non-null action only
 *   when the server has auth enabled.
 * @param modifier Optional [Modifier] applied to the outermost container.
 */
@Composable
fun IslandLayout(
	isDarkTheme: Boolean,
	onToggleTheme: () -> Boolean,
	languageTag: String?,
	dateFormat: DateFormat,
	onLanguageChange: (String?) -> Unit,
	onFormatChange: (DateFormat) -> Unit,
	onPersistLocale: (String?, DateFormat) -> Boolean,
	onLogout: (() -> Unit)? = null,
	modifier: Modifier = Modifier,
) {
	val pdfViewModel: PdfViewerViewModel = viewModel { PdfViewerViewModel() }
	val pdfState by pdfViewModel.state.collectAsState()
	val scope = rememberCoroutineScope()
	val documentSaver = LocalDocumentSaver.current

	val capabilitiesViewModel = viewModel {
		CapabilitiesViewModel(KoinPlatform.getKoinOrNull()?.getOrNull<CapabilitiesRepository>())
	}
	val capabilities by capabilitiesViewModel.capabilities.collectAsState()
	val serverOrganizationName = capabilities.organizationName
	val documentTitle = brandedTitle(LocalOrganizationName.current, serverOrganizationName)
	LaunchedEffect(documentTitle) { updateDocumentTitle(documentTitle) }
	
	val signatureViewModel: SignatureViewModel? = koinViewModelOrNull { koin ->
		SignatureViewModel(
			koin.get<ValidateDocumentUseCase>(),
			koin.get<ConfigRepository>(),
			trustedListRefreshPort = koin.getOrNull<TrustedListRefreshPort>(),
		)
	}
	val signatureValidationBlocked by (signatureViewModel?.validationBlocked ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(false)
	}).collectAsState()
	val signatureTrustedListProgress by (signatureViewModel?.trustedListLoadProgress ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(cz.pizavo.omnisign.domain.model.trust.TrustedListLoadProgress())
	}).collectAsState()
	val signatureState by (signatureViewModel?.state ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow<SignaturePanelState>(SignaturePanelState.Idle())
	}).collectAsState()
	
	val profileViewModel: ProfileViewModel? = koinViewModelOrNull { koin ->
		ProfileViewModel(
			koin.get<ManageProfileUseCase>(),
			koin.get<GetConfigUseCase>(),
			koin.getOrNull<CredentialStore>(),
			koin.getOrNull<TrustStore>(),
		)
	}
	val profileState by (profileViewModel?.state ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(ProfileListState())
	}).collectAsState()
	val profileHasEditChanges by (profileViewModel?.hasEditChanges ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(false)
	}).collectAsState()
	
	val settingsViewModel: SettingsViewModel? = koinViewModelOrNull { koin ->
		SettingsViewModel(
			koin.get<GetConfigUseCase>(),
			koin.get<SetGlobalConfigUseCase>(),
			koin.getOrNull<ConfigRepository>(),
			koin.getOrNull<CredentialStore>(),
			koin.getOrNull<SchedulerPort>(),
			autoDetectedExecutablePath = resolveExecutablePath(),
			isLinuxDesktop = isLinuxPlatform(),
			trustedListRefreshPort = koin.getOrNull<TrustedListRefreshPort>(),
			configArchive = koin.getOrNull<ConfigArchivePort>(),
			trustStore = koin.getOrNull<TrustStore>(),
			renewalRunRecordStore = koin.getOrNull<RenewalRunRecordStore>(),
			renewalActivityProbe = koin.getOrNull<RenewalActivityProbe>(),
			policyAlgorithmDates = koin.getOrNull<PolicyAlgorithmDatesPort>(),
		)
	}
	val renewalStatusViewModel: RenewalStatusViewModel? = koinViewModelOrNull { koin ->
		RenewalStatusViewModel(
			runRecordStore = koin.getOrNull<RenewalRunRecordStore>(),
			activityProbe = koin.getOrNull<RenewalActivityProbe>(),
		)
	}
	val renewalNeedsAttention by (renewalStatusViewModel?.needsAttention ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(false)
	}).collectAsState()

	val settingsState by (settingsViewModel?.state ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(GlobalConfigEditState())
	}).collectAsState()
	val settingsHasChanges by (settingsViewModel?.hasChanges ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(false)
	}).collectAsState()
	val settingsLoaded by (settingsViewModel?.loaded ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(true)
	}).collectAsState()
	val trustedListRefreshing by (settingsViewModel?.trustedListRefreshing ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(false)
	}).collectAsState()
	val trustedListLastRefreshAt by (settingsViewModel?.trustedListLastRefreshAt ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow<kotlin.time.Instant?>(null)
	}).collectAsState()
	val trustedListLoadProgress by (settingsViewModel?.trustedListLoadProgress ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(cz.pizavo.omnisign.domain.model.trust.TrustedListLoadProgress())
	}).collectAsState()
	val trustedListsNotDownloaded by (settingsViewModel?.trustedListsNotDownloaded ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(emptyList<String>())
	}).collectAsState()
	val trustedListsNotUsable by (settingsViewModel?.trustedListsNotUsable ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(emptyList<cz.pizavo.omnisign.domain.model.text.LocalizableText>())
	}).collectAsState()
	var showSettingsDialog by remember { mutableStateOf(false) }

	LaunchedEffect(showSettingsDialog) {
		renewalStatusViewModel?.refresh()
		if (!showSettingsDialog) profileViewModel?.refresh()
	}
	LaunchedEffect(showSettingsDialog, profileState.activeProfile, profileState.profiles) {
		if (!showSettingsDialog) signatureViewModel?.refreshRequiredSources()
	}
	var initialSettingsCategory by remember { mutableStateOf<SettingsCategory?>(null) }
	var settingsLanguageBaseline by remember { mutableStateOf(languageTag) }
	var settingsFormatBaseline by remember { mutableStateOf(dateFormat) }
	
	val renewalJobAssigner: RenewalJobAssigner? = remember {
		runCatching {
			val koin = KoinPlatform.getKoinOrNull() ?: return@runCatching null
			RenewalJobAssigner(
				configRepository = koin.get<ConfigRepository>(),
				schedulerPort = koin.getOrNull<SchedulerPort>(),
				autoDetectedExecutablePath = resolveExecutablePath(),
			)
		}.recover { if (it is NoDefinitionFoundException || it.cause is NoDefinitionFoundException) null else throw it }.getOrNull()
	}
	
	val toastService = remember { ToastService() }

	/**
	 * Says in a toast that a choice of the user's holds only until the app closes, unless it was [saved].
	 */
	fun reportUnlessSaved(saved: Boolean) {
		if (saved) return
		toastService.show(
			ToastMessage(ToastText.Resource(Res.string.islandlayout_choice_not_saved), duration = ToastDuration.Long),
		)
	}

	val trustedListRefreshPort = remember { KoinPlatform.getKoinOrNull()?.getOrNull<TrustedListRefreshPort>() }
	val trustedListFailure by (trustedListRefreshPort?.lastFailure ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow<TrustedListRefreshFailure?>(null)
	}).collectAsState()
	LaunchedEffect(trustedListFailure) {
		val text = when (val failure = trustedListFailure) {
			null -> return@LaunchedEffect
			is TrustedListRefreshFailure.EuLotl -> ToastText.Resource(Res.string.tlloadingbar_refresh_failed_lotl)
			is TrustedListRefreshFailure.EuLotlAndOthers ->
				ToastText.Resource(Res.string.tlloadingbar_refresh_failed_lotl_and_others)
			is TrustedListRefreshFailure.CustomList ->
				ToastText.Resource(Res.string.tlloadingbar_refresh_failed_custom, listOf(failure.name))
			is TrustedListRefreshFailure.Multiple -> ToastText.Resource(Res.string.tlloadingbar_refresh_failed_several)
		}
		toastService.show(
			ToastMessage(
				text = text,
				actionLabel = ToastText.Resource(Res.string.tlloadingbar_refresh_retry),
				onAction = {
					trustedListRefreshPort?.let { port ->
						scope.launch { withContext(Dispatchers.Default) { runCatching { port.refreshNow() } } }
					}
				},
				duration = ToastDuration.Long,
			),
		)
	}

	val signingViewModel: SigningViewModel? = koinViewModelOrNull { koin ->
		SigningViewModel(
			koin.get<SignDocumentUseCase>(),
			koin.get<ListCertificatesUseCase>(),
			koin.get<UnlockTokenUseCase>(),
			koin.get<LoadFileCertificatesUseCase>(),
			koin.get<ConfigRepository>(),
			koin.getOrNull<TokenService>(),
			renewalJobAssigner,
			toastService = toastService,
		)
	}
	val signingState by (signingViewModel?.state ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow<SigningDialogState>(SigningDialogState.Idle)
	}).collectAsState()
	val signingRenewalOffer by (signingViewModel?.pendingRenewalOffer ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow<RenewalJobOfferState?>(null)
	}).collectAsState()
	val signingDiagnosticSnapshot by (signingViewModel?.diagnosticSnapshot ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow<cz.pizavo.omnisign.domain.service.Pkcs11DiagnosticSnapshot?>(null)
	}).collectAsState()
	var showSigningDialog by remember { mutableStateOf(false) }
	
	val timestampViewModel: TimestampViewModel? = koinViewModelOrNull { koin ->
		TimestampViewModel(
			koin.get<ExtendDocumentUseCase>(),
			koin.get<GetDocumentTimestampInfoUseCase>(),
			koin.get<ConfigRepository>(),
			renewalJobAssigner,
			prefetchInspection = !isWebPlatform(),
		)
	}
	val timestampState by (timestampViewModel?.state ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow<TimestampDialogState>(TimestampDialogState.Idle)
	}).collectAsState()
	val timestampRenewalOffer by (timestampViewModel?.pendingRenewalOffer ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow<RenewalJobOfferState?>(null)
	}).collectAsState()
	var showTimestampDialog by remember { mutableStateOf(false) }
	val producedDocumentLoads = remember(scope) { ProducedDocumentLoads(scope) }
	
	val trustedCertsViewModel: TrustedCertsViewModel? = koinViewModelOrNull { koin ->
		TrustedCertsViewModel(koin.get<GetConfigUseCase>(), koin.getOrNull<TrustStore>())
	}
	val trustedCertsState by (trustedCertsViewModel?.state ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow(TrustedCertsPanelState())
	}).collectAsState()
	LaunchedEffect(settingsLoaded) {
		if (settingsLoaded) trustedCertsViewModel?.refresh()
	}
	
	val tlBuilderViewModel: TlBuilderViewModel? = if (isWebPlatform()) null else koinViewModelOrNull { koin ->
		TlBuilderViewModel(koin.getOrNull<TrustedListCompilerPort>())
	}
	val tlBuilderState by (tlBuilderViewModel?.state ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow<TlBuilderDialogState>(TlBuilderDialogState.Idle)
	}).collectAsState()
	var showTlBuilderDialog by remember { mutableStateOf(false) }
	val openTlBuilder: ((register: (CustomTrustedListConfig) -> Unit) -> Unit)? =
		tlBuilderViewModel?.let { viewModel ->
			{ register ->
				viewModel.open(register = register)
				showTlBuilderDialog = true
			}
		}
	
	val passwordController: PasswordDialogController? = remember {
		KoinPlatform.getKoinOrNull()?.getOrNull()
	}
	val passwordRequest by (passwordController?.request ?: remember {
		kotlinx.coroutines.flow.MutableStateFlow<PasswordDialogRequest?>(null)
	}).collectAsState()
	
	val documentOpenController = remember { KoinPlatform.getKoinOrNull()?.getOrNull<DocumentOpenController>() }
	val documentLoadOrder = remember { DocumentLoadOrder() }

	/**
	 * Shows [document] in the viewer and hands it to the Signature panel and the Timestamp dialog.
	 */
	fun showDocument(document: PdfDocumentInfo) {
		pdfViewModel.onDocumentLoaded(document)
		signatureViewModel?.onDocumentChanged(document)
		timestampViewModel?.onDocumentChanged(document)
	}

	/**
	 * Opens [platformFile] in the viewer and the panels, or names it in a toast when it cannot be read; an open
	 * cancelled meanwhile, or overtaken by a newer load, does neither.
	 */
	suspend fun openDocument(platformFile: PlatformFile) {
		openPdf(
			file = platformFile,
			order = documentLoadOrder,
			load = { loadPdfFromPlatformFile(it) },
			show = { showDocument(it) },
			reportFailure = {
				toastService.show(
					ToastMessage(
						text = ToastText.Resource(Res.string.islandlayout_open_document_failed, listOf(platformFile.name)),
						duration = ToastDuration.Long,
					),
				)
			},
		)
	}

	val filePickerLauncher = rememberFilePickerLauncher(
		type = FileKitType.File(extensions = listOf("pdf")),
	) { platformFile: PlatformFile? ->
		if (platformFile != null) {
			scope.launch { openDocument(platformFile) }
		}
	}

	/**
	 * Reloads [outputFile], the document a signing or timestamp dialog produced, into the viewer and the panels,
	 * falling back to [producedDocument], as one of the [producedDocumentLoads] that a document the operating system
	 * asks to open meanwhile waits for. A document the user picks meanwhile is shown instead.
	 */
	fun reloadProducedDocument(outputFile: String, producedDocument: PdfDocumentInfo?) =
		producedDocumentLoads.load {
			reloadPdf(
				filePath = outputFile,
				fallbackDoc = producedDocument,
				order = documentLoadOrder,
				load = { loadPdfFromPath(it) },
				show = { showDocument(it) },
			)
		}

	OpenRequestedDocuments(
		controller = documentOpenController,
		held = openRequestsHeld(
			signingDialogOpen = showSigningDialog,
			timestampDialogOpen = showTimestampDialog,
			producedDocumentLoading = producedDocumentLoads.loading,
		),
		open = { openDocument(it) },
	)
	
	val leftPanels = remember(capabilities.canValidate) {
			SidePanel.entries.filter {
				it.side == PanelSide.Left && (it != SidePanel.Signature || capabilities.canValidate)
			}
		}
	val rightPanels = remember { SidePanel.entries.filter { it.side == PanelSide.Right } }
	
	var activeLeftPanel by remember { mutableStateOf<SidePanel?>(null) }
	var activeRightPanel by remember { mutableStateOf<SidePanel?>(null) }
	var debugLoggingOn by remember { mutableStateOf(isDebugLoggingEnabled()) }
	
	var leftPanelWidth by remember { mutableStateOf(Dp.Unspecified) }
	var rightPanelWidth by remember { mutableStateOf(Dp.Unspecified) }

	val trustStore = remember { KoinPlatform.getKoinOrNull()?.getOrNull<TrustStore>() }
	val activeProfileName = profileState.activeProfile
	val trustedCertAdder = remember(trustStore, activeProfileName) {
		trustStore?.takeIf { !it.readOnly }?.let { store ->
			TrustedCertificateAdder(
				activeProfileName = activeProfileName,
				store = store,
				onChanged = { trustedCertsViewModel?.refresh() },
			)
		}
	}

	val platformUriHandler = LocalUriHandler.current
	val uriHandler = remember(platformUriHandler, toastService) {
		FailureReportingUriHandler(platformUriHandler, toastService)
	}

	CompositionLocalProvider(
		LocalToastService provides toastService,
		LocalUriHandler provides uriHandler,
		LocalTrustedCertificateAdder provides trustedCertAdder,
		LocalServerOrganizationName provides serverOrganizationName,
	) {
		Box(modifier = modifier.fillMaxSize()) {
			Column(modifier = Modifier.fillMaxSize()) {
				IslandToolbar(
					isDarkTheme = isDarkTheme,
					onToggleTheme = { reportUnlessSaved(onToggleTheme()) },
					onOpenFile = { filePickerLauncher.launch() },
					onOpenSettings = {
						settingsViewModel?.load()
						settingsLanguageBaseline = languageTag
						settingsFormatBaseline = dateFormat
						showSettingsDialog = true
					},
					onSign = {
						val doc = pdfState.document
						if (doc != null) {
							signingViewModel?.open(doc, allowTimestamping = capabilities.canTimestamp)
							showSigningDialog = true
						}
					},
					onTimestamp = {
						val doc = pdfState.document
						if (doc != null) {
							timestampViewModel?.open(doc)
							showTimestampDialog = true
						}
					},
					canSign = capabilities.canSign,
					canTimestamp = capabilities.canTimestamp,
					fileLoaded = pdfState.document != null,
					onLogout = onLogout,
					renewalNeedsAttention = renewalNeedsAttention,
				)
				
				if (showSettingsDialog) {
					val localeChanged = languageTag != settingsLanguageBaseline || dateFormat != settingsFormatBaseline
					SettingsDialog(
						state = settingsState,
						hasChanges = settingsHasChanges || localeChanged,
						onFieldChange = { transform -> settingsViewModel?.updateState(transform) },
						onSave = {
							if (localeChanged) reportUnlessSaved(onPersistLocale(languageTag, dateFormat))
							settingsLanguageBaseline = languageTag
							settingsFormatBaseline = dateFormat
							if (settingsHasChanges) {
								settingsViewModel?.save(onSuccess = {
									trustedCertsViewModel?.refresh()
									showSettingsDialog = false
									initialSettingsCategory = null
								})
							} else {
								showSettingsDialog = false
								initialSettingsCategory = null
							}
						},
						onDismiss = {
							onLanguageChange(settingsLanguageBaseline)
							onFormatChange(settingsFormatBaseline)
							showSettingsDialog = false
							initialSettingsCategory = null
						},
						onBuildTl = openTlBuilder,
						initialCategory = initialSettingsCategory,
						trustedListRefreshing = trustedListRefreshing,
						trustedListLastRefreshAt = trustedListLastRefreshAt,
						trustedListLoadProgress = trustedListLoadProgress,
						trustedListsNotDownloaded = trustedListsNotDownloaded,
						trustedListsNotUsable = trustedListsNotUsable,
						onRefreshTrustedLists = { settingsViewModel?.refreshTrustedListsNow() },
						onExportConfig = {
							scope.launch {
								val viewModel = settingsViewModel ?: return@launch
								val bytes = viewModel.buildConfigArchive() ?: return@launch
								viewModel.onArchiveSaved(exportConfigArchive(bytes, "omnisign-config"))
							}
						},
						onImportConfig = {
							scope.launch {
								val viewModel = settingsViewModel ?: return@launch
								viewModel.onArchiveChosen(importConfigArchive())
							}
						},
						backupEnabled = settingsViewModel?.canBackup == true,
						readOnly = isWebPlatform(),
						loading = !settingsLoaded,
						onStageTrustedCert = { bytes, type, source ->
							settingsViewModel?.stageGlobalTrustedCert(bytes, type, source)
						},
						readExpiringAlgorithms = settingsViewModel?.readExpiringAlgorithms,
						languageTag = languageTag,
						dateFormat = dateFormat,
						onLanguageChange = onLanguageChange,
						onFormatChange = onFormatChange,
					)
				}

				if (showSigningDialog) {
					LaunchedEffect(signingState) {
						(signingState as? SigningDialogState.AwaitingSave)?.let { awaiting ->
							val bytes = signingViewModel?.pendingOutputBytes ?: return@let
							val outcome = documentSaver(bytes, awaiting.suggestedName, "pdf", awaiting.inputDirectory)
							signingViewModel.completeSave(outcome)
							if (outcome is SaveOutcome.SavedNameUnknown) {
								toastService.show(
									ToastMessage(
										text = ToastText.Resource(Res.string.save_not_reopened),
										duration = ToastDuration.Long,
									),
								)
							}
						}
					}
					SigningDialog(
						state = signingState,
						canTimestamp = capabilities.canTimestamp,
						onFieldChange = { transform -> signingViewModel?.updateState(transform) },
						onSign = { signingViewModel?.sign() },
						onAbortRevocation = { signingViewModel?.abortAfterRevocationWarning() },
						onAcceptRevocation = { signingViewModel?.acceptRevocationWarning() },
						onUnlockToken = { tokenId -> signingViewModel?.unlockToken(tokenId) },
						onImportPkcs12 = { filePath -> signingViewModel?.loadPkcs12File(filePath) },
						onRescan = { signingViewModel?.rescan() },
						onShowDiagnostic = { signingViewModel?.showDiagnostic() },
						onDismiss = {
							if (signingState is SigningDialogState.Success) {
								val outputFile = (signingState as SigningDialogState.Success).outputFile
								val reloadDoc = signingViewModel?.signedDocument
								reloadProducedDocument(outputFile, reloadDoc)
							}
							signingViewModel?.dismiss()
							showSigningDialog = false
						},
					)
				}
				
				signingDiagnosticSnapshot?.let { snapshot ->
					Pkcs11DiagnosticDialog(
						snapshot = snapshot,
						onDismiss = { signingViewModel?.dismissDiagnostic() },
						onOpenPkcs11Settings = if (settingsViewModel != null) {
							{
								signingViewModel?.dismissDiagnostic()
								initialSettingsCategory = SettingsCategory.Pkcs11Libraries
								settingsViewModel.load()
								settingsLanguageBaseline = languageTag
								settingsFormatBaseline = dateFormat
								showSettingsDialog = true
							}
						} else null,
						onOpenDropDirectory = snapshot.dropDirectoryPath?.let { dropDir ->
							{ openInFileExplorer(dropDir) }
						},
					)
				}
				
				if (showTimestampDialog) {
					LaunchedEffect(timestampState) {
						(timestampState as? TimestampDialogState.AwaitingSave)?.let { awaiting ->
							val bytes = timestampViewModel?.pendingOutputBytes ?: return@let
							val outcome = documentSaver(bytes, awaiting.suggestedName, "pdf", awaiting.inputDirectory)
							timestampViewModel.completeSave(outcome)
							if (outcome is SaveOutcome.SavedNameUnknown) {
								toastService.show(
									ToastMessage(
										text = ToastText.Resource(Res.string.save_not_reopened),
										duration = ToastDuration.Long,
									),
								)
							}
						}
					}
					TimestampDialog(
						state = timestampState,
						onFieldChange = { transform -> timestampViewModel?.updateState(transform) },
						onExtend = { timestampViewModel?.extend() },
						onAbortRevocation = { timestampViewModel?.abortAfterRevocationWarning() },
						onAcceptRevocation = { timestampViewModel?.acceptRevocationWarning() },
						onDismiss = {
							if (timestampState is TimestampDialogState.Success) {
								val outputFile = (timestampState as TimestampDialogState.Success).outputFile
								val reloadDoc = timestampViewModel?.extendedDocument
								reloadProducedDocument(outputFile, reloadDoc)
							}
							timestampViewModel?.dismiss()
							showTimestampDialog = false
						},
					)
				}
				
				if (signingRenewalOffer != null) {
					RenewalJobOfferDialog(
						state = signingRenewalOffer!!,
						onAssignExisting = { jobName -> signingViewModel?.assignToExistingJob(jobName) },
						onCreateNew = { job -> signingViewModel?.createAndAssignJob(job) },
						onDismiss = { signingViewModel?.dismissRenewalOffer() },
					)
				}
				
				if (timestampRenewalOffer != null) {
					RenewalJobOfferDialog(
						state = timestampRenewalOffer!!,
						onAssignExisting = { jobName -> timestampViewModel?.assignToExistingJob(jobName) },
						onCreateNew = { job -> timestampViewModel?.createAndAssignJob(job) },
						onDismiss = { timestampViewModel?.dismissRenewalOffer() },
					)
				}
				
				if (showTlBuilderDialog) {
					TlBuilderDialog(
						state = tlBuilderState,
						onFieldChange = { transform -> tlBuilderViewModel?.updateState(transform) },
						onAddTsp = { tlBuilderViewModel?.addTsp() },
						onRemoveTsp = { id -> tlBuilderViewModel?.removeTsp(id) },
						onAddService = { tspIndex -> tlBuilderViewModel?.addService(tspIndex) },
						onRemoveService = { id -> tlBuilderViewModel?.removeService(id) },
						onCompile = {
							(tlBuilderState as? TlBuilderDialogState.Editing)?.let { editing ->
								tlBuilderViewModel?.compileToChosenFile {
									chooseSaveDestination(
										suggestedName = editing.name.ifBlank { "trusted-list" },
										extension = "xml",
										initialDirectory = editing.outputDirectory.ifBlank { null },
									)
								}
							}
						},
						onBackToForm = { tlBuilderViewModel?.backToForm() },
						onDismiss = {
							tlBuilderViewModel?.dismiss()
							showTlBuilderDialog = false
						},
					)
				}
				
				passwordRequest?.let { req ->
					PasswordPrompt(request = req, controller = passwordController)
				}
				
				BoxWithConstraints(
					modifier = Modifier
						.weight(1f)
						.padding(start = 4.dp, end = 4.dp, bottom = 8.dp),
				) {
					val defaultPanelWidth = maxWidth * IslandSidePanelDefaultFraction
					val effectiveLeftWidth = if (leftPanelWidth == Dp.Unspecified) defaultPanelWidth else leftPanelWidth
					val effectiveRightWidth =
						if (rightPanelWidth == Dp.Unspecified) defaultPanelWidth else rightPanelWidth
					
					val sideBarCount = (if (leftPanels.isNotEmpty()) 1 else 0) +
							(if (rightPanels.isNotEmpty()) 1 else 0)
					val gapCount = sideBarCount + 1 +
							(if (activeLeftPanel != null) 1 else 0) +
							(if (activeRightPanel != null) 1 else 0)
					val fixedChrome = SideBarWidth * sideBarCount + 4.dp * gapCount
					val panelWidthCap = (maxWidth - SideBarWidth * sideBarCount) / 3
					val safeMinPanelWidth = maxOf(0.dp, minOf(IslandSidePanelMinWidth, panelWidthCap))
					val oppositeRight = if (activeRightPanel != null) effectiveRightWidth else 0.dp
					val oppositeLeft = if (activeLeftPanel != null) effectiveLeftWidth else 0.dp
					val maxLeftPanelWidth = (maxWidth - fixedChrome - oppositeRight)
						.coerceIn(safeMinPanelWidth, maxOf(safeMinPanelWidth, panelWidthCap))
					val maxRightPanelWidth = (maxWidth - fixedChrome - oppositeLeft)
						.coerceIn(safeMinPanelWidth, maxOf(safeMinPanelWidth, panelWidthCap))
					
					Row(
						modifier = Modifier.fillMaxSize(),
						horizontalArrangement = Arrangement.spacedBy(4.dp),
					) {
						IslandSideBar(
							panels = leftPanels,
							activePanel = activeLeftPanel,
							onPanelToggle = { panel ->
								activeLeftPanel = if (activeLeftPanel == panel) null else panel
							},
							tooltipPlacement = TooltipPlacement.End,
						)
						
						IslandSidePanel(
							visible = activeLeftPanel != null,
							title = activeLeftPanel?.label() ?: "",
							contentKey = activeLeftPanel,
							onClose = { activeLeftPanel = null },
							panelWidth = effectiveLeftWidth.coerceAtMost(maxLeftPanelWidth),
							defaultWidth = defaultPanelWidth,
							maxPanelWidth = maxLeftPanelWidth,
							onWidthChange = { leftPanelWidth = it },
							fromEnd = false,
							headerActions = if (activeLeftPanel == SidePanel.Signature &&
								pdfState.document != null
							) {
								{
									if (signatureState is SignaturePanelState.Loaded) {
										val reportDateFormat = LocalAppDateFormat.current
										val reportLanguage = LocalAppLocale.current
										ExportReportMenu(
											availableFormats = signatureViewModel?.availableExportFormats()
												?: emptyList(),
											onFormatSelected = { format ->
												if (signatureViewModel == null) return@ExportReportMenu
												scope.launch {
													val text = renderInAppLanguage { render ->
														signatureViewModel.exportReport(
															format, reportDateFormat, reportLanguage, render,
														)
													} ?: return@launch
													val outcome = exportTextToFile(
														text = text,
														suggestedName = signatureViewModel.suggestedReportFileName(format)
															?: "validation-report",
														extension = format.extension,
													)
													if (outcome is SaveOutcome.Failed) {
														toastService.show(
															ToastMessage(
																text = ToastText.Resource(
																	Res.string.exportreport_failed,
																	listOf(outcome.reason),
																),
																duration = ToastDuration.Long,
															),
														)
													}
												}
											},
										)
									}
									
									TooltipBox(
										tooltip = { Tooltip { Text(text = stringResource(Res.string.islandlayout_refresh_signatures)) } },
										state = rememberTooltipState(),
									) {
										IconButton(
											variant = IconButtonVariant.Ghost,
											enabled = !signatureValidationBlocked,
											onClick = { signatureViewModel?.loadSignatures() },
										) {
											Icon(
												painter = painterResource(Res.drawable.icon_refresh),
												contentDescription = stringResource(Res.string.islandlayout_refresh_signatures),
												modifier = Modifier.size(20.dp),
											)
										}
									}
								}
							} else null,
							modifier = Modifier.fillMaxHeight(),
						) {
							when (activeLeftPanel) {
								SidePanel.Signature -> SignaturePanel(
									state = signatureState,
									onLoadSignatures = { signatureViewModel?.loadSignatures() },
									validationBlocked = signatureValidationBlocked,
									trustedListLoadProgress = signatureTrustedListProgress,
								)
								
								else -> {}
							}
						}
						
						IslandContentCard(
							modifier = Modifier.weight(1f).fillMaxHeight(),
						) {
							PdfViewerContent(
								state = pdfState,
								onPreviousPage = pdfViewModel::previousPage,
								onNextPage = pdfViewModel::nextPage,
								onZoomIn = pdfViewModel::zoomIn,
								onZoomOut = pdfViewModel::zoomOut,
								onResetZoom = pdfViewModel::resetZoom,
							)
						}
						
						val isEditingProfile = activeRightPanel == SidePanel.Profiles &&
								profileState.mode is ProfilePanelMode.Editing
						val profilesReadOnly = isWebPlatform()
						val rightPanelTitle = if (isEditingProfile) profileFormTitle(readOnly = profilesReadOnly)
						else activeRightPanel?.label() ?: ""
						
						IslandSidePanel(
							visible = activeRightPanel != null,
							title = rightPanelTitle,
							contentKey = activeRightPanel to isEditingProfile,
							onClose = {
								if (isEditingProfile) profileViewModel?.cancelEdit()
								activeRightPanel = null
							},
							panelWidth = effectiveRightWidth.coerceAtMost(maxRightPanelWidth),
							defaultWidth = defaultPanelWidth,
							maxPanelWidth = maxRightPanelWidth,
							onWidthChange = { rightPanelWidth = it },
							fromEnd = true,
							onBack = if (isEditingProfile) {
								{ profileViewModel?.cancelEdit() }
							} else null,
							modifier = Modifier.fillMaxHeight(),
						) {
							when (activeRightPanel) {
								SidePanel.Profiles -> ProfilesPanel(
									state = profileState,
									readOnly = profilesReadOnly,
									onToggleActive = { profileViewModel?.toggleActive(it) },
									onEdit = { profileViewModel?.startEdit(it) },
									onDelete = { profileViewModel?.delete(it) },
									onAdd = { profileViewModel?.startCreate() },
									onDeselectActive = { profileViewModel?.deselectActive() },
									onConfirmCreate = { profileViewModel?.confirmCreate(it) },
									onCancelCreate = { profileViewModel?.cancelCreate() },
									onFieldChange = { transform -> profileViewModel?.updateEditState(transform) },
									onSaveEdit = { profileViewModel?.saveEdit() },
									hasEditChanges = profileHasEditChanges,
									onBuildTl = openTlBuilder,
									onStageTrustedCert = { bytes, type, source ->
										profileViewModel?.stageEditedProfileTrustedCert(bytes, type, source)
									},
								)
								
								SidePanel.TrustedCerts -> TrustedCertsPanel(state = trustedCertsState)

								SidePanel.Help -> HelpPanel(
									debugLoggingEnabled = debugLoggingOn,
									onDebugLoggingChange = { debugLoggingOn = it },
								)

								null, SidePanel.Signature -> {}
							}
						}
						
						IslandSideBar(
							panels = rightPanels,
							activePanel = activeRightPanel,
							indicatedPanels = if (debugLoggingOn) setOf(SidePanel.Help) else emptySet(),
							onPanelToggle = { panel ->
								activeRightPanel = if (activeRightPanel == panel) null else {
									if (panel == SidePanel.Profiles) profileViewModel?.refresh()
									if (panel == SidePanel.TrustedCerts) trustedCertsViewModel?.refresh()
									panel
								}
							},
							tooltipPlacement = TooltipPlacement.Start,
						)
					}
				}
			}
			
			ToastHost(
				service = toastService,
				modifier = Modifier
					.align(Alignment.BottomEnd)
					.padding(end = 60.dp, bottom = 72.dp),
				suppressWhenDialogOpen = true,
			)
		}
	}
}
