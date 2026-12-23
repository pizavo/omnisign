package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.model.ProfileEditState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * UI tests for the tri-state toggles of [ProfileEditPanel] in the web's read-only view of a profile: each is disabled,
 * the two for the signature and the archival timestamp included, so none looks as if a click could change it.
 */
@OptIn(ExperimentalTestApi::class)
class ProfileEditPanelReadOnlyTest : FunSpec({

	/** Whether each segment of the panel's toggles takes a click, from the top down, in a panel that is [readOnly]. */
	fun segmentsEnabled(readOnly: Boolean): List<Boolean> {
		val segments = mutableListOf<Boolean>()
		runComposeUiTest {
			setContent {
				LumoTheme {
					Column {
						ProfileEditPanel(
							state = ProfileEditState(profileName = "work"),
							onFieldChange = {},
							onSave = {},
							readOnly = readOnly,
						)
					}
				}
			}
			segments += onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
				.fetchSemanticsNodes()
				.map { SemanticsProperties.Disabled !in it.config }
		}
		return segments
	}

	test("every segment of the four toggles is disabled in the read-only view and enabled in the editor") {
		segmentsEnabled(readOnly = true) shouldBe List(12) { false }
		segmentsEnabled(readOnly = false) shouldBe List(12) { true }
	}
})
