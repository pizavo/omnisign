package cz.pizavo.omnisign.lumo.components.textfield

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.input.TextFieldValue
import cz.pizavo.omnisign.lumo.LocalContentColor
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.textfield.base.TextFieldColors
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * UI tests for the [TextFieldValue] overloads of [TextField], [OutlinedTextField] and [UnderlinedTextField]: the
 * decoration they draw around the text, such as a leading icon, takes its colors from the colors the caller passes,
 * as the decoration of the [String] overloads does, rather than from the defaults.
 */
@OptIn(ExperimentalTestApi::class)
class TextFieldValueColorsTest : FunSpec({

	/** A field drawn with a [TextFieldValue], by name, as a composable taking its colors and its leading icon. */
	val fields: Map<String, @Composable (colors: TextFieldColors, leadingIcon: @Composable () -> Unit) -> Unit> = mapOf(
		"TextField" to { colors, leadingIcon ->
			TextField(value = TextFieldValue("text"), onValueChange = {}, colors = colors, leadingIcon = leadingIcon)
		},
		"OutlinedTextField" to { colors, leadingIcon ->
			OutlinedTextField(
				value = TextFieldValue("text"),
				onValueChange = {},
				colors = colors,
				leadingIcon = leadingIcon,
			)
		},
		"UnderlinedTextField" to { colors, leadingIcon ->
			UnderlinedTextField(
				value = TextFieldValue("text"),
				onValueChange = {},
				colors = colors,
				leadingIcon = leadingIcon,
			)
		},
	)

	/** The defaults of the field named [name]. */
	@Composable
	fun defaultsOf(name: String): TextFieldColors = when (name) {
		"TextField" -> TextFieldDefaults.colors()
		"OutlinedTextField" -> OutlinedTextFieldDefaults.colors()
		else -> UnderlinedTextFieldDefaults.colors()
	}

	fields.forEach { (name, field) ->
		test("$name, given a TextFieldValue, draws its leading icon in the color passed for it, not the default one") {
			var drawn: Color? = null
			runComposeUiTest {
				setContent {
					LumoTheme {
						field(defaultsOf(name).copy(unfocusedLeadingIconColor = Color.Magenta)) {
							drawn = LocalContentColor.current
						}
					}
				}
				waitForIdle()
			}
			drawn shouldBe Color.Magenta
		}
	}
})
