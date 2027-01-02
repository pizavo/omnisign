package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import arrow.core.right
import cz.pizavo.omnisign.data.service.SelfExecutableResolver
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.ExpiringAlgorithm
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.port.PolicyAlgorithmDatesPort
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.SetGlobalConfigUseCase
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.savingConfigRepository
import cz.pizavo.omnisign.ui.platform.LocalAppDateFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import cz.pizavo.omnisign.ui.platform.LocalDocumentSaver
import io.kotest.core.spec.style.FunSpec
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.datetime.LocalDate
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

/**
 * UI test for the Algorithm Expiry panel as [IslandLayout] shows it: the algorithms come from the
 * [PolicyAlgorithmDatesPort] that Koin holds, and the agreement to the expert mode ends with the dialog, though the
 * ViewModel of the settings lives on.
 *
 * The configuration and the policy are fakes, Koin holds little else, and nothing is saved: the shell gets a
 * [LocalUriHandler] that opens nothing and a [LocalDocumentSaver] that saves nothing.
 */
@OptIn(ExperimentalTestApi::class)
class IslandLayoutAlgorithmExpiryTest : FunSpec({

	test("the settings show the dates of the policy, and are locked again when they are opened again") {
		val config = AppConfig(global = GlobalConfig())
		val repository = savingConfigRepository()
		coEvery { repository.loadConfig() } returns config.right()
		coEvery { repository.getCurrentConfig() } returns config
		val port = mockk<PolicyAlgorithmDatesPort>()
		every { port.expiringAlgorithms(ValidationPolicyType.DEFAULT_ETSI, any()) } returns
			listOf(ExpiringAlgorithm("RSA", 1900, LocalDate(2100, 1, 1))).right()
		val executable = mockk<SelfExecutableResolver>()
		every { executable.resolve() } returns null
		val uriHandler = mockk<UriHandler>(relaxed = true)
		val date = "Until 2100-01-01, as in the validation policy"
		startKoin {
			modules(
				module {
					single<ConfigRepository> { repository }
					single<PolicyAlgorithmDatesPort> { port }
					single<SelfExecutableResolver> { executable }
					single { GetConfigUseCase(repository) }
					single { SetGlobalConfigUseCase(repository) }
				},
			)
		}
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(
						LocalViewModelStoreOwner provides rememberViewModelStoreOwner(),
						LocalUriHandler provides uriHandler,
						LocalAppLocale provides "en",
						LocalAppDateFormat provides DateFormat.ISO_8601,
						LocalDocumentSaver provides { _, _, _, _ -> error("Nothing is saved in this test") },
					) {
						LumoTheme(isDarkTheme = false) {
							IslandLayout(
								isDarkTheme = false,
								onToggleTheme = { true },
								languageTag = null,
								dateFormat = DateFormat.ISO_8601,
								onLanguageChange = {},
								onFormatChange = {},
								onPersistLocale = { _, _ -> true },
							)
						}
					}
				}
				repeat(2) {
					onNodeWithContentDescription("Open settings").performClick()
					waitForIdle()
					onNodeWithText("Validation").performClick()
					waitForIdle()
					onNodeWithText("Algorithm Expiry").performClick()
					waitUntil(timeoutMillis = 10_000) {
						onAllNodesWithText(date).fetchSemanticsNodes().isNotEmpty()
					}
					onNodeWithText(date).assertIsNotEnabled()

					onNodeWithText("Turn on expert mode").performClick()
					onNodeWithText("I understand, turn it on").performClick()
					waitForIdle()
					onNodeWithText(date).assertIsEnabled()
					onNodeWithText("Cancel").performClick()
					waitForIdle()
				}
			}
		} finally {
			stopKoin()
		}
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}
})
