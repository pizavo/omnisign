package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.model.ProfileEditState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.customtl_build_button
import omnisign.composeapp.generated.resources.profileedit_trusted_lists_title
import omnisign.composeapp.generated.resources.warning_timestamp_password_in_clear
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [ProfileEditPanel]: a trusted list the Trusted List builder compiles from a profile's editor
 * is staged into that profile's trusted lists, as one added with the add form is. A timestamp server reached
 * over plain http with a username is warned of, since it receives the password in clear text.
 */
@OptIn(ExperimentalTestApi::class)
class ProfileEditPanelTest : FunSpec({

	test("a list the builder compiles from the profile editor is staged into the profile, replacing one of its name") {
		val title = getString(Res.string.profileedit_trusted_lists_title)
		val build = getString(Res.string.customtl_build_button)
		val replaced = CustomTrustedListConfig(name = "corporate", source = "file:///C:/lists/old.xml")
		val kept = CustomTrustedListConfig(name = "partners", source = "https://tl.omnisign.test/partners.xml")
		val built = CustomTrustedListConfig(name = "corporate", source = "file:///C:/lists/corporate.xml")
		var staged = ProfileEditState(profileName = "work", customTrustedLists = listOf(replaced, kept))

		runComposeUiTest {
			setContent {
				LumoTheme {
					var state by remember { mutableStateOf(staged) }
					Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
						ProfileEditPanel(
							state = state,
							onFieldChange = { transform ->
								state = transform(state)
								staged = state
							},
							onSave = {},
							onBuildTl = { register -> register(built) },
						)
					}
				}
			}
			onNodeWithText(title).performScrollTo().performClick()
			onNodeWithText(build).performScrollTo().performClick()
		}

		staged.customTrustedLists shouldBe listOf(kept, built)
	}

	test("the profile's timestamp server warns that a plain http server with a username gets the password in clear") {
		val warning = getString(Res.string.warning_timestamp_password_in_clear)
		var state by mutableStateOf(
			ProfileEditState(
				profileName = "work",
				timestampEnabled = true,
				timestampUrl = "http://tsa.example.com/tsr",
				timestampUsername = "alice",
			)
		)

		runComposeUiTest {
			setContent {
				LumoTheme {
					Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
						ProfileEditPanel(state = state, onFieldChange = {}, onSave = {})
					}
				}
			}
			onNodeWithText(warning).assertExists()

			state = state.copy(timestampUrl = "https://tsa.example.com/tsr")
			waitForIdle()
			onNodeWithText(warning).assertDoesNotExist()
		}
	}

})
