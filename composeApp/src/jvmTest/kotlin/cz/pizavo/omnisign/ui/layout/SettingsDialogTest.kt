package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.model.SettingsCategory
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.customtl_build_button
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [SettingsDialog]: a trusted list the Trusted List builder compiles from Settings is
 * staged into the global trusted lists being edited, as one added with the add form is, and the form
 * is view-only while the configuration is still being read.
 */
@OptIn(ExperimentalTestApi::class)
class SettingsDialogTest : FunSpec({

	test("a list the builder compiles from Settings is staged into the global lists, replacing one of its name") {
		val build = getString(Res.string.customtl_build_button)
		val replaced = CustomTrustedListConfig(name = "corporate", source = "file:///C:/lists/old.xml")
		val kept = CustomTrustedListConfig(name = "partners", source = "https://tl.omnisign.test/partners.xml")
		val built = CustomTrustedListConfig(name = "corporate", source = "file:///C:/lists/corporate.xml")
		var staged = GlobalConfigEditState(customTrustedLists = listOf(replaced, kept))

		runComposeUiTest {
			setContent {
				LumoTheme {
					var state by remember { mutableStateOf(staged) }
					SettingsDialog(
						state = state,
						hasChanges = false,
						onFieldChange = { transform ->
							state = transform(state)
							staged = state
						},
						onSave = {},
						onDismiss = {},
						onBuildTl = { register -> register(built) },
						initialCategory = SettingsCategory.CustomTrustedLists,
					)
				}
			}
			onNodeWithText(build).performScrollTo().performClick()
		}

		staged.customTrustedLists shouldBe listOf(kept, built)
	}

	test("while the configuration is read, no toggle of the form can be changed") {
		val uriHandler = object : UriHandler {
			/** Open nothing: a test never leaves the dialog. */
			override fun openUri(uri: String) = Unit
		}

		/** The number of toggles in the Signing defaults that can be changed, while [loading] or once loaded. */
		fun changeableToggles(loading: Boolean): Int {
			var count = 0
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalUriHandler provides uriHandler) {
						LumoTheme {
							SettingsDialog(
								state = GlobalConfigEditState(),
								hasChanges = false,
								onFieldChange = {},
								onSave = {},
								onDismiss = {},
								initialCategory = SettingsCategory.SigningDefaults,
								loading = loading,
							)
						}
					}
				}
				count = onAllNodes(isToggleable() and isEnabled()).fetchSemanticsNodes().size
			}
			return count
		}

		changeableToggles(loading = true) shouldBe 0
		(changeableToggles(loading = false) > 0) shouldBe true
	}
})
