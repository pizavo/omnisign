package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.ui.model.ProfileError
import cz.pizavo.omnisign.ui.model.ProfileListState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.profiles_add_profile
import omnisign.composeapp.generated.resources.profiles_no_profiles
import org.jetbrains.compose.resources.getString

/**
 * UI tests for the list of [ProfilesPanel]: while the stored configuration cannot be read, the panel shows why, does
 * not say that no profile exists, and offers no way to add one.
 */
@OptIn(ExperimentalTestApi::class)
class ProfilesPanelTest : FunSpec({

	/**
	 * Show [ProfilesPanel] in [state] with a link handler that opens nothing, and run [check] on it.
	 */
	fun showPanel(state: ProfileListState, check: ComposeUiTest.() -> Unit) {
		val opened = mutableListOf<String>()
		val uriHandler = object : UriHandler {
			override fun openUri(uri: String) {
				opened += uri
			}
		}
		runComposeUiTest {
			setContent {
				CompositionLocalProvider(LocalUriHandler provides uriHandler) {
					ProfilesPanel(
						state = state,
						onToggleActive = {},
						onEdit = {},
						onDelete = {},
						onAdd = {},
						onDeselectActive = {},
						onConfirmCreate = {},
						onCancelCreate = {},
						onFieldChange = {},
						onSaveEdit = {},
					)
				}
			}
			check()
		}
		opened.shouldBeEmpty()
	}

	test("while the configuration cannot be read, the panel shows why, lists nothing and cannot add a profile") {
		val addLabel = getString(Res.string.profiles_add_profile)
		val noProfiles = getString(Res.string.profiles_no_profiles)
		val state = ProfileListState(
			error = ProfileError.Domain(LocalizableText.Literal("The configuration file config.json cannot be read.")),
			configUnreadable = true,
		)

		showPanel(state) {
			onNodeWithText("The configuration file config.json cannot be read.").assertIsDisplayed()
			onNodeWithContentDescription(addLabel).assertIsNotEnabled()
			onAllNodesWithText(noProfiles).fetchSemanticsNodes().shouldBeEmpty()
		}
	}

	test("with a configuration that holds no profile, the panel says so and can add one") {
		val addLabel = getString(Res.string.profiles_add_profile)
		val noProfiles = getString(Res.string.profiles_no_profiles)

		showPanel(ProfileListState()) {
			onNodeWithText(noProfiles).assertIsDisplayed()
			onNodeWithContentDescription(addLabel).assertIsEnabled()
		}
	}
})
