package cz.pizavo.omnisign.ui.layout

import cz.pizavo.omnisign.BuildConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlin.io.path.Path
import kotlin.io.path.readText

/**
 * Verifies [HelpIssueUrl], the link of the Help panel's **Report an issue on GitHub**, against the repository's bug
 * report form: it opens that form and fills in a text field the form has, and the form asks for the log archive a
 * link cannot attach. Gradle runs the specs in the module's directory, so the form lies in the folder above.
 */
class HelpIssueUrlTest : FunSpec({

	val parameters = HelpIssueUrl.substringAfter('?').split('&').associate { parameter ->
		parameter.substringBefore('=') to parameter.substringAfter('=')
	}

	/** The bug report form, each of its fields under its `id`. */
	fun formFields(): Map<String, String> =
		Path("..", ".github", "ISSUE_TEMPLATE", parameters.getValue("template")).readText()
			.split("\n  - type: ")
			.mapNotNull { field ->
				Regex("""\n    id: (\S+)""").find(field)?.let { it.groupValues[1] to field }
			}
			.toMap()

	test("the link opens the bug report form with the app's version, and claims no label, body or platform") {
		HelpIssueUrl.substringBefore('?') shouldBe "https://github.com/pizavo/omnisign/issues/new"
		parameters shouldBe mapOf("template" to "bug_report.yml", "version" to BuildConfig.VERSION)
	}

	test("the field the link fills in is a text field of the form") {
		val filledIn = parameters.keys - "template"

		filledIn.map { formFields().getValue(it).substringBefore('\n').trim() } shouldContainExactly listOf("input")
	}

	test("the form says where the exported log archive goes") {
		formFields().getValue("logs") shouldContain "Export logs in the Help panel"
	}
})
