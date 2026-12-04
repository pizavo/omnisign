package cz.pizavo.omnisign.domain.model.text

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty

/**
 * Verifies against the JVM's Unicode tables that [shownInReport] writes as escapes exactly those
 * characters outside the Basic Multilingual Plane that Unicode counts as format characters, and keeps
 * every other one whole. The common code has no table of the categories of such characters and lists
 * them itself, so this spec fails when the Unicode version of the JVM adds or moves one.
 */
class SupplementaryFormatCharactersTest : FunSpec({

	test("escapes exactly the characters outside the Basic Multilingual Plane that are format characters") {
		val mismatched = (Character.MIN_SUPPLEMENTARY_CODE_POINT..Character.MAX_CODE_POINT).filter { codePoint ->
			val text = String(Character.toChars(codePoint))
			val escaped = shownInReport(text) != text
			escaped != (Character.getType(codePoint) == Character.FORMAT.toInt())
		}

		mismatched.map { "U+%X".format(it) }.shouldBeEmpty()
	}
})
