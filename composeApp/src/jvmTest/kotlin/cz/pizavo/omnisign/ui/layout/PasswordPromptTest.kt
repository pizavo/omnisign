package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.platform.PasswordDialogController
import cz.pizavo.omnisign.ui.platform.PasswordDialogRequest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_cancel
import omnisign.composeapp.generated.resources.action_confirm
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [PasswordPrompt]: each prompt gets a dialog of its own, so that a PIN typed for one prompt is never
 * confirmed for the next, even when the next is shown before the first one's dialog has left the screen, and the
 * dialog's buttons answer the prompt it shows. The dialog hands on the exact text typed, wrapped so that neither the
 * answer nor the prompt prints it.
 */
@OptIn(ExperimentalTestApi::class)
class PasswordPromptTest : FunSpec({

	test("a prompt that follows another at once starts with an empty field, and its answer goes to it alone") {
		val confirm = getString(Res.string.action_confirm)
		val answers = mutableListOf<Pair<PasswordDialogRequest, Sensitive<String>?>>()
		val first = PasswordDialogRequest(prompt = "PIN of card A", title = "Card A")
		val second = PasswordDialogRequest(prompt = "PIN of card B", title = "Card B")
		var shown by mutableStateOf(first)

		runComposeUiTest {
			setContent {
				LumoTheme { PasswordPrompt(request = shown, controller = recording(answers)) }
			}
			onNode(hasSetTextAction()).performTextInput("1111")
			runOnIdle { shown = second }

			onNodeWithText("Card B").assertExists()
			onNodeWithText(confirm).assertIsNotEnabled()
			onNode(hasSetTextAction()).performTextInput("2222")
			onNodeWithText(confirm).performClick()
		}

		answers shouldBe listOf(second to "2222".sensitive())
	}

	test("a prompt with the same text as the one it follows still starts with an empty field") {
		val confirm = getString(Res.string.action_confirm)
		val answers = mutableListOf<Pair<PasswordDialogRequest, Sensitive<String>?>>()
		val first = PasswordDialogRequest(prompt = "PIN of card A", title = "Card A")
		val second = PasswordDialogRequest(prompt = "PIN of card A", title = "Card A")
		var shown by mutableStateOf(first)

		runComposeUiTest {
			setContent {
				LumoTheme { PasswordPrompt(request = shown, controller = recording(answers)) }
			}
			onNode(hasSetTextAction()).performTextInput("1111")
			runOnIdle { shown = second }

			onNodeWithText(confirm).assertIsNotEnabled()
			onNode(hasSetTextAction()).performTextInput("2222")
			onNodeWithText(confirm).performClick()
		}

		answers shouldBe listOf(second to "2222".sensitive())
	}

	test("the Confirm button and the Done key hand on the exact text typed, which the answer does not print") {
		val confirm = getString(Res.string.action_confirm)
		val answers = mutableListOf<Pair<PasswordDialogRequest, Sensitive<String>?>>()
		val clicked = PasswordDialogRequest(prompt = "Password of the keystore", title = "Keystore")
		val entered = PasswordDialogRequest(prompt = "PIN of card A", title = "Card A")
		var shown by mutableStateOf(clicked)

		runComposeUiTest {
			setContent {
				LumoTheme { PasswordPrompt(request = shown, controller = recording(answers)) }
			}
			onNode(hasSetTextAction()).performTextInput(" Řeřicha € ")
			onNodeWithText(confirm).performClick()
			runOnIdle { shown = entered }
			onNode(hasSetTextAction()).performImeAction()
			onNode(hasSetTextAction()).performTextInput("Tajemství")
			onNode(hasSetTextAction()).performImeAction()
		}

		answers.map { (request, password) -> request to password?.value } shouldBe
			listOf(clicked to " Řeřicha € ", entered to "Tajemství")
		answers.toString() shouldNotContain "Řeřicha"
		answers.toString() shouldNotContain "Tajemství"
	}

	test("Cancel answers the prompt shown, with no password") {
		val cancel = getString(Res.string.action_cancel)
		val answers = mutableListOf<Pair<PasswordDialogRequest, Sensitive<String>?>>()
		val shown = PasswordDialogRequest(prompt = "PIN of card A", title = "Card A")

		runComposeUiTest {
			setContent {
				LumoTheme { PasswordPrompt(request = shown, controller = recording(answers)) }
			}
			onNodeWithText(cancel).performClick()
		}

		answers shouldBe listOf(shown to null)
	}
})

/**
 * A controller that records each answer in [answers], beside the prompt it was given for.
 */
private fun recording(
	answers: MutableList<Pair<PasswordDialogRequest, Sensitive<String>?>>,
) = object : PasswordDialogController {
	override val request: StateFlow<PasswordDialogRequest?> = MutableStateFlow(null)

	override fun complete(request: PasswordDialogRequest, password: Sensitive<String>?) {
		answers += request to password
	}
}
