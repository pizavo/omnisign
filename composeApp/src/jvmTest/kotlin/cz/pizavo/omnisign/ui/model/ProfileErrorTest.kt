package cz.pizavo.omnisign.ui.model

import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import io.kotest.core.spec.style.FunSpec
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.profile_error_name_required
import omnisign.composeapp.generated.resources.profile_error_tsa_password_not_kept
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [resolve], which turns a [ProfileError] into the text the profile panels show.
 */
@OptIn(ExperimentalTestApi::class)
class ProfileErrorTest : FunSpec({

	test("a TSA password the credential store cannot keep reads as the message that says why and what to do") {
		val message = getString(Res.string.profile_error_tsa_password_not_kept)
		runComposeUiTest {
			setContent { BasicText(ProfileError.TsaPasswordNotKept.resolve()) }

			onNodeWithText(message).assertExists()
		}
	}

	test("a blank profile name reads as the message asking for one") {
		val message = getString(Res.string.profile_error_name_required)
		runComposeUiTest {
			setContent { BasicText(ProfileError.NameRequired.resolve()) }

			onNodeWithText(message).assertExists()
		}
	}

	test("a domain error reads as its own text") {
		val error = ProfileError.Domain(LocalizableText.Literal("The profile could not be saved"))
		runComposeUiTest {
			setContent { BasicText(error.resolve()) }

			onNodeWithText("The profile could not be saved").assertExists()
		}
	}
})
