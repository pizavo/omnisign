package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import arrow.core.right
import cz.pizavo.omnisign.api.model.responses.CapabilitiesResponse
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.repository.CapabilitiesRepository
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.platform.LocalAppDateFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.islandcard_content_description
import omnisign.composeapp.generated.resources.profiles_edit_profile
import omnisign.composeapp.generated.resources.sidepanel_profiles_cd
import omnisign.composeapp.generated.resources.sidepanel_signature_cd
import omnisign.composeapp.generated.resources.sidepanel_trustedcerts_cd
import omnisign.composeapp.generated.resources.toolbar_sign_description
import omnisign.composeapp.generated.resources.trustedcertspanel_view_only_hint
import org.jetbrains.compose.resources.getString
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * UI tests for the tool panels of [IslandLayout]: a panel opens at its top when the user switches to it from another
 * one on the same side that was scrolled down, and so does the form of a profile chosen at the end of the list; the
 * Profiles panel is titled as an edit of the profile while it shows the form of one, which the desktop app lets the
 * user change; and the document area reaches the left edge when the server does not permit validation, whose panel is
 * the only one on that side.
 *
 * Koin holds only what the panels under test need, over a mocked configuration, trust store and list of the operations
 * a server permits, so every other Koin-backed view model is absent and nothing reaches a token, a keychain or a
 * server, and the [LocalUriHandler] opens nothing.
 */
@OptIn(ExperimentalTestApi::class)
class IslandLayoutPanelsTest : FunSpec({

	/**
	 * Starts Koin with what the Profiles and the Trusted Certificates panels need, over a configuration of profiles
	 * named [profiles] and a trust store that trusts the certificates named [subjects] globally.
	 */
	fun startPanelsKoin(profiles: List<String>, subjects: List<String>) {
		val config = AppConfig(global = GlobalConfig(), profiles = profiles.associateWith { ProfileConfig(name = it) })
		val configRepository = mockk<ConfigRepository>()
		coEvery { configRepository.getCurrentConfig() } returns config
		coEvery { configRepository.loadConfig() } returns config.right()
		val now = Clock.System.now()
		val trustStore = mockk<TrustStore>()
		every { trustStore.readOnly } returns false
		coEvery { trustStore.list(ofType<TrustScope.Profile>()) } returns emptyList<TrustedCertificate>().right()
		coEvery { trustStore.list(TrustScope.Global) } returns subjects.map { subject ->
			TrustedCertificate(
				fingerprint = "sha256-$subject",
				subjectDN = subject,
				notBefore = now - 1.days,
				notAfter = now + 365.days,
				type = TrustedCertificateType.CA,
			)
		}.right()
		startKoin {
			modules(
				module {
					single { GetConfigUseCase(configRepository) }
					single { ManageProfileUseCase(configRepository, trustStore) }
					single<TrustStore> { trustStore }
				},
			)
		}
	}

	/**
	 * Starts Koin with a server that permits [operations], as the web app has.
	 */
	fun startServerKoin(vararg operations: String) {
		val capabilitiesRepository = mockk<CapabilitiesRepository>()
		coEvery { capabilitiesRepository.get() } returns CapabilitiesResponse(
			allowedOperations = operations.toList(),
			profiles = emptyList(),
			maxFileSize = 1_024,
			authEnabled = false,
		).right()
		startKoin { modules(module { single<CapabilitiesRepository> { capabilitiesRepository } }) }
	}

	/**
	 * Shows the shell in the app's light theme, with a view model store of its own, in a window of 900 by 360, too low
	 * for a long panel.
	 */
	fun ComposeUiTest.showShell() {
		val uriHandler = mockk<UriHandler>(relaxed = true)
		setContent {
			CompositionLocalProvider(
				LocalViewModelStoreOwner provides rememberViewModelStoreOwner(),
				LocalUriHandler provides uriHandler,
				LocalAppLocale provides "en",
				LocalAppDateFormat provides DateFormat.SYSTEM,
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
						modifier = Modifier.size(900.dp, 360.dp),
					)
				}
			}
		}
	}

	/**
	 * Waits until a node shows [text].
	 */
	fun ComposeUiTest.waitForText(text: String) {
		waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
	}

	/**
	 * Shows the shell over a server that permits [operations], and returns where the document area starts, measured
	 * from the left edge of the window, once the icon described as [shownWhenRead] tells that the shell has read them.
	 */
	suspend fun documentAreaLeft(shownWhenRead: String, vararg operations: String): Dp {
		val documentArea = getString(Res.string.islandcard_content_description)
		var left = Dp.Unspecified
		startServerKoin(*operations)
		try {
			runComposeUiTest {
				showShell()
				waitUntil(timeoutMillis = 10_000) {
					onAllNodesWithContentDescription(shownWhenRead).fetchSemanticsNodes().isNotEmpty()
				}
				left = onNodeWithContentDescription(documentArea).getUnclippedBoundsInRoot().left
			}
		} finally {
			stopKoin()
		}
		return left
	}

	test("the Trusted Certificates panel opens at its top after the Profiles panel was scrolled down") {
		val profilesIcon = getString(Res.string.sidepanel_profiles_cd)
		val certificatesIcon = getString(Res.string.sidepanel_trustedcerts_cd)
		val certificatesHint = getString(Res.string.trustedcertspanel_view_only_hint)
		val names = (1..40).map { "Profile $it" }
		startPanelsKoin(profiles = names, subjects = (1..40).map { "CN=Authority $it" })
		try {
			runComposeUiTest {
				showShell()
				onNodeWithContentDescription(profilesIcon).performClick()
				waitForText(names.last())
				onNodeWithText(names.last()).performScrollTo().assertIsDisplayed()
				onNodeWithText(names.first()).assertIsNotDisplayed()

				onNodeWithContentDescription(certificatesIcon).performClick()
				waitForText("CN=Authority 40")

				onNodeWithText(certificatesHint).assertIsDisplayed()
				onNodeWithText("CN=Authority 40").assertIsNotDisplayed()
			}
		} finally {
			stopKoin()
		}
	}

	test("the form of a profile opens at its top after the list of profiles was scrolled down") {
		val profilesIcon = getString(Res.string.sidepanel_profiles_cd)
		val editButton = getString(Res.string.profiles_edit_profile)
		val names = (10..49).map { "Profile $it" }
		startPanelsKoin(profiles = names, subjects = emptyList())
		try {
			runComposeUiTest {
				showShell()
				onNodeWithContentDescription(profilesIcon).performClick()
				waitForText(names.last())
				onAllNodesWithContentDescription(editButton).onLast().performScrollTo().performClick()

				waitForText("Edit Profile")
				onNodeWithText(names.last()).assertIsDisplayed()
			}
		} finally {
			stopKoin()
		}
	}

	test("the Profiles panel is titled as an edit while it shows the form of a profile") {
		val profilesIcon = getString(Res.string.sidepanel_profiles_cd)
		val editButton = getString(Res.string.profiles_edit_profile)
		startPanelsKoin(profiles = listOf("Thesis"), subjects = emptyList())
		try {
			runComposeUiTest {
				showShell()
				onNodeWithContentDescription(profilesIcon).performClick()
				waitForText("Thesis")
				onNodeWithContentDescription(editButton).performClick()

				waitForText("Edit Profile")
			}
		} finally {
			stopKoin()
		}
	}

	test("the document area reaches the left edge when the server does not permit validation") {
		val sign = getString(Res.string.toolbar_sign_description)

		documentAreaLeft(sign, "SIGN", "TIMESTAMP") shouldBe 4.dp
	}

	test("the document area leaves room for the Signature icon when the server permits validation") {
		val signature = getString(Res.string.sidepanel_signature_cd)

		documentAreaLeft(signature, "VALIDATE") shouldBe 4.dp + SideBarWidth + 4.dp
	}
})
