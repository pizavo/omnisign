package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import cz.pizavo.omnisign.ui.platform.absoluteGlobExample
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import java.util.Locale

/**
 * UI tests for the texts [RenewalJobsSection] puts together from what the user typed: in English, Czech and Slovak
 * alike, each is worded in the language of the app throughout.
 */
@OptIn(ExperimentalTestApi::class)
class RenewalJobsSectionLanguageTest : FunSpec({

	val dir = tempdir().toPath().toString()

	/** Every text shown, each as one string. */
	fun ComposeUiTest.texts(): List<String> =
		onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
			.fetchSemanticsNodes()
			.flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

	/**
	 * Show [content] under the language [tag] and run [check] on it, then restore the JVM's default locale, which the
	 * desktop's [LocalAppLocale] sets.
	 */
	fun shownIn(tag: String, content: @Composable () -> Unit, check: ComposeUiTest.() -> Unit) {
		val locale = Locale.getDefault()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) { Column { content() } }
				}
				withClue(tag) { check() }
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	/** The words of the renewal jobs section in one language: its labels, then the texts under test. */
	class JobTexts(
		val name: String,
		val globs: String,
		val add: String,
		val backupsOff: String,
		val amber: String,
		val rejected: String,
		val taken: String,
	)

	test("the renewal jobs section words its warnings, errors and a job without backups in the app's language") {
		val texts = mapOf(
			"en" to JobTexts(
				name = "Name",
				globs = "Glob patterns",
				add = "Add",
				backupsOff = "Backups: off",
				amber = "Amber globs (allowed — double-check): target directory not found; " +
					"matches no PDFs (non-PDF extension).",
				rejected = "Each glob must be an absolute path with a file pattern (e.g. ${absoluteGlobExample()}): " +
					"docs/*.pdf, in/*.pdf",
				taken = "A renewal job named 'Archive' already exists.",
			),
			"cs" to JobTexts(
				name = "Název",
				globs = "Vzory glob",
				add = "Přidat",
				backupsOff = "Zálohy: vypnuto",
				amber = "Sporné vzory glob (povoleny – zkontrolujte): cílová složka neexistuje; " +
					"neodpovídá žádným souborům PDF (jiná přípona).",
				rejected = "Každý vzor glob musí být absolutní cesta se vzorem názvu souboru " +
					"(např. ${absoluteGlobExample()}): docs/*.pdf, in/*.pdf",
				taken = "Úloha obnovení s názvem 'Archive' již existuje.",
			),
			"sk" to JobTexts(
				name = "Názov",
				globs = "Vzory glob",
				add = "Pridať",
				backupsOff = "Zálohy: vypnuté",
				amber = "Žlté vzory (povolené – overte): cieľový priečinok neexistuje; " +
					"nezodpovedá žiadnym súborom PDF (iná prípona).",
				rejected = "Každý vzor glob musí byť absolútna cesta so vzorom názvu súboru " +
					"(napr. ${absoluteGlobExample()}): docs/*.pdf, in/*.pdf",
				taken = "Úloha obnovy s názvom 'Archive' už existuje.",
			),
		)
		texts.forEach { (tag, expected) ->
			val archive = RenewalJob(name = "Archive", globs = listOf("$dir/*.pdf"), backupRetention = 0)
			var state by mutableStateOf(GlobalConfigEditState(renewalJobs = listOf(archive)))
			shownIn(tag, { RenewalJobsSection(state = state, onFieldChange = { state = it(state) }) }) {
				texts() shouldContain expected.backupsOff

				val globs = onNode(hasSetTextAction() and hasText(expected.globs))
				globs.performTextInput("$dir/none/*.pdf; $dir/*.xml")
				globs.performImeAction()
				texts() shouldContain expected.amber

				onNode(hasSetTextAction() and hasText(expected.name)).performTextInput("Archive")
				onNode(hasText(expected.add) and hasClickAction()).performClick()
				texts() shouldContain expected.taken

				globs.performTextInput("docs/*.pdf, in/*.pdf")
				globs.performImeAction()
				texts() shouldContain expected.rejected
			}
		}
	}
})
