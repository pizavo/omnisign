package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedSourceId
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.trust.TrustedListLoadProgress
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.port.TrustedListRefreshPort
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.savingConfigRepository
import cz.pizavo.omnisign.ui.platform.DocumentOpenController
import cz.pizavo.omnisign.ui.platform.LocalAppDateFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import cz.pizavo.omnisign.ui.platform.LocalDocumentSaver
import cz.pizavo.omnisign.ui.platform.OsDocumentOpenController
import cz.pizavo.omnisign.ui.platform.SaveOutcome
import io.github.vinceglb.filekit.PlatformFile
import io.kotest.core.spec.style.FunSpec
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_save
import omnisign.composeapp.generated.resources.customtl_remove_description
import omnisign.composeapp.generated.resources.islandlayout_refresh_signatures
import omnisign.composeapp.generated.resources.profileedit_trusted_lists_title
import omnisign.composeapp.generated.resources.profiles_deselect_profile
import omnisign.composeapp.generated.resources.profiles_edit_profile
import omnisign.composeapp.generated.resources.profiles_select_profile
import omnisign.composeapp.generated.resources.settings_close_description
import omnisign.composeapp.generated.resources.sidepanel_profiles_cd
import omnisign.composeapp.generated.resources.sidepanel_signature_cd
import omnisign.composeapp.generated.resources.toolbar_settings_description
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.jetbrains.compose.resources.getString
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File

/**
 * UI tests for when [IslandLayout] finds out again which trusted lists a validation waits for. While a list the
 * settings or the selected profile name is being downloaded, the Signature panel's refresh button is disabled, and it
 * follows the settings and the profiles as they are saved, not as they were when the app started.
 *
 * One custom trusted list is being downloaded throughout. The configuration is held in memory, and Koin holds only
 * what the Signature and the Profiles panels need, so nothing reaches a trusted list, a token or a keychain, and
 * nothing is validated. The shell gets a [LocalUriHandler] that opens nothing and a [LocalDocumentSaver] that saves
 * nothing.
 */
@OptIn(ExperimentalTestApi::class)
class IslandLayoutTrustedListsTest : FunSpec({

	val downloading = CustomTrustedListConfig(name = "Corporate", source = "https://tl.omnisign.test/corporate.xml")
	val withoutLists = ValidationConfig(useEuLotl = false)
	val withList = withoutLists.copy(customTrustedLists = listOf(downloading))
	val profile = "Thesis"

	/**
	 * Returns a configuration repository that keeps the configuration in [stored].
	 */
	fun repositoryOver(stored: MutableStateFlow<AppConfig>): ConfigRepository {
		val repository = savingConfigRepository()
		coEvery { repository.loadConfig() } answers { stored.value.right() }
		coEvery { repository.getCurrentConfig() } answers { stored.value }
		coEvery { repository.saveConfig(any()) } answers {
			stored.value = firstArg()
			Unit.right()
		}
		coEvery { repository.setActiveProfile(any()) } answers {
			stored.value = stored.value.copy(activeProfile = firstArg())
			Unit.right()
		}
		return repository
	}

	/**
	 * Starts Koin with what the Signature and the Profiles panels need over the configuration in [stored], while
	 * [downloading] is being downloaded, and with [controller] passing on the requests to open documents.
	 */
	fun startShellKoin(stored: MutableStateFlow<AppConfig>, controller: DocumentOpenController) {
		val configRepository = repositoryOver(stored)
		val trustStore = mockk<TrustStore>()
		every { trustStore.readOnly } returns true
		coEvery { trustStore.list(any()) } returns emptyList<TrustedCertificate>().right()
		val port = mockk<TrustedListRefreshPort>()
		every { port.running } returns
			MutableStateFlow(setOf(TrustedSourceId.CustomList(downloading.source, downloading.signingCertPath)))
		every { port.trustedListLoadProgress } returns MutableStateFlow(TrustedListLoadProgress())
		every { port.lastFailure } returns MutableStateFlow(null)
		startKoin {
			modules(
				module {
					single<DocumentOpenController> { controller }
					single<ConfigRepository> { configRepository }
					single<TrustStore> { trustStore }
					single<TrustedListRefreshPort> { port }
					single { ValidateDocumentUseCase(mockk()) }
					single { GetConfigUseCase(configRepository) }
					single { ManageProfileUseCase(configRepository, trustStore) }
				},
			)
		}
	}

	/**
	 * Returns a new temporary file that holds a PDF of one page.
	 */
	fun pdfFile(): File =
		File.createTempFile("trusted-lists-", ".pdf").apply {
			deleteOnExit()
			PDDocument().use { document ->
				document.addPage(PDPage())
				document.save(this)
			}
		}

	/**
	 * Shows the shell in the app's light theme, with a view model store of its own.
	 */
	fun ComposeUiTest.showShell() {
		val uriHandler = mockk<UriHandler>(relaxed = true)
		val saver: suspend (ByteArray, String, String, String?) -> SaveOutcome = { _, _, _, _ ->
			error("Nothing is saved in these tests")
		}
		setContent {
			CompositionLocalProvider(
				LocalViewModelStoreOwner provides rememberViewModelStoreOwner(),
				LocalUriHandler provides uriHandler,
				LocalAppLocale provides "en",
				LocalAppDateFormat provides DateFormat.SYSTEM,
				LocalDocumentSaver provides saver,
			) {
				LumoTheme(isDarkTheme = false) {
					IslandLayout(
						isDarkTheme = false,
						onToggleTheme = { true },
						languageTag = null,
						dateFormat = DateFormat.SYSTEM,
						onLanguageChange = {},
						onFormatChange = {},
						onPersistLocale = { _, _ -> true },
					)
				}
			}
		}
	}

	/**
	 * Clicks the node described as [description] once there is one.
	 */
	fun ComposeUiTest.clickDescribed(description: String) {
		waitUntil(timeoutMillis = 10_000) {
			onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
		}
		onNodeWithContentDescription(description).performClick()
	}

	/**
	 * Shows the shell over a configuration of [validation] and of one profile with [profileValidation], which is
	 * selected when [selected] is set, opens a document, the Signature and the Profiles panel, and runs [check] with
	 * the configuration and with a function that waits until the refresh button of the Signature panel is enabled, or
	 * until it is disabled.
	 */
	suspend fun checkShell(
		validation: ValidationConfig,
		profileValidation: ValidationConfig?,
		selected: Boolean,
		check: ComposeUiTest.(stored: MutableStateFlow<AppConfig>, awaitRefresh: (Boolean) -> Unit) -> Unit,
	) {
		val refresh = getString(Res.string.islandlayout_refresh_signatures)
		val signaturePanel = getString(Res.string.sidepanel_signature_cd)
		val profilesPanel = getString(Res.string.sidepanel_profiles_cd)
		val stored = MutableStateFlow(
			AppConfig(
				global = GlobalConfig(validation = validation),
				profiles = mapOf(profile to ProfileConfig(name = profile, validation = profileValidation)),
				activeProfile = profile.takeIf { selected },
			),
		)
		val controller = OsDocumentOpenController()
		startShellKoin(stored, controller)
		try {
			runComposeUiTest {
				showShell()
				controller.offer(PlatformFile(pdfFile()))
				clickDescribed(signaturePanel)
				clickDescribed(profilesPanel)
				check(stored) { enabled ->
					val state = if (enabled) isEnabled() else isNotEnabled()
					waitUntil(timeoutMillis = 10_000) {
						onAllNodes(hasContentDescription(refresh) and state).fetchSemanticsNodes().isNotEmpty()
					}
				}
			}
		} finally {
			stopKoin()
		}
	}

	test("a validation waits for the lists of the profile the user selects, and no longer once it is deselected") {
		val select = getString(Res.string.profiles_select_profile)
		val deselect = getString(Res.string.profiles_deselect_profile)
		checkShell(withoutLists, profileValidation = withList, selected = false) { _, awaitRefresh ->
			awaitRefresh(true)

			clickDescribed(select)
			awaitRefresh(false)

			clickDescribed(deselect)
			awaitRefresh(true)
		}
	}

	test("a validation no longer waits for a list the user removes from the selected profile") {
		val edit = getString(Res.string.profiles_edit_profile)
		val lists = getString(Res.string.profileedit_trusted_lists_title)
		val removeList = getString(Res.string.customtl_remove_description, downloading.name)
		val save = getString(Res.string.action_save)
		checkShell(withoutLists, profileValidation = withList, selected = true) { _, awaitRefresh ->
			awaitRefresh(false)

			clickDescribed(edit)
			waitUntil(timeoutMillis = 10_000) {
				onAllNodesWithText(lists).fetchSemanticsNodes().isNotEmpty()
			}
			onNodeWithText(lists).performScrollTo().performClick()
			onNodeWithContentDescription(removeList).performScrollTo().performClick()
			onNodeWithText(save).performScrollTo().performClick()
			awaitRefresh(true)
		}
	}

	test("a validation waits for the lists of the settings as they are when the settings dialog closes") {
		val settings = getString(Res.string.toolbar_settings_description)
		val close = getString(Res.string.settings_close_description)
		checkShell(withoutLists, profileValidation = null, selected = false) { stored, awaitRefresh ->
			awaitRefresh(true)

			clickDescribed(settings)
			stored.value = stored.value.copy(global = GlobalConfig(validation = withList))
			clickDescribed(close)
			awaitRefresh(false)
		}
	}
})
