package cz.pizavo.omnisign.ui.layout

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe

/**
 * Checks that the one place that shows [text] shows all of it: no line of it is cut off or left out, and, where it is
 * the label of a button ([onOneLine]), it is not broken into several lines either.
 */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertShownInFull(text: String, onOneLine: Boolean = false) {
	onNodeWithText(text).assertIsDisplayed()
	val layouts = mutableListOf<TextLayoutResult>()
	val node = onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
	node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
	withClue("$text: laid out as ${layouts.map { "${it.size} in ${it.lineCount} lines" }}") {
		layouts.map { it.hasVisualOverflow } shouldBe listOf(false)
		node.boundsInRoot.size.width shouldBe node.size.width.toFloat()
		node.boundsInRoot.size.height shouldBe node.size.height.toFloat()
		if (onOneLine) layouts.single().lineCount shouldBe 1
	}
}
