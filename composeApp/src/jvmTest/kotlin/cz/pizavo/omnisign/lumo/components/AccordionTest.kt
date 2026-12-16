package cz.pizavo.omnisign.lumo.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import java.util.Locale

/**
 * UI tests for [Accordion]: its header tells assistive technology, in the user's language, whether its body is
 * expanded or collapsed.
 */
@OptIn(ExperimentalTestApi::class)
class AccordionTest : FunSpec({

	/** Matches a node whose state description is [description]. */
	fun stateDescribedAs(description: String): SemanticsMatcher =
		SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, description)

	test("in Czech, the header reads as collapsed, and as expanded once it is clicked") {
		val locale = Locale.getDefault()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides "cs") {
						LumoTheme {
							Accordion(
								headerContent = { Text(text = "Podpisy") },
								bodyContent = { Text(text = "Obsah") },
							)
						}
					}
				}
				onNodeWithText("Podpisy").assert(stateDescribedAs("Sbaleno"))
				onNodeWithText("Podpisy").performClick()
				onNodeWithText("Podpisy").assert(stateDescribedAs("Rozbaleno"))
			}
		} finally {
			Locale.setDefault(locale)
		}
	}
})
