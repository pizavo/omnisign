package cz.pizavo.omnisign.ui

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.allPluralStringResources
import omnisign.composeapp.generated.resources.allStringArrayResources
import omnisign.composeapp.generated.resources.allStringResources
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.Path
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.io.path.walk

/**
 * Verifies that the desktop and web apps use every text their resources hold: each string, string array and plural
 * is named in the Kotlin sources of `commonMain`, `jvmMain` or `webMain`, so that translators keep no text the app
 * never shows. Gradle runs the specs in the module's directory, where those sources lie under `src`.
 */
@OptIn(ExperimentalPathApi::class)
class StringResourceUsageTest : FunSpec({

	/** A Kotlin identifier, as a resource accessor such as `Res.string.action_cancel` names its resource. */
	val identifier = Regex("""\w+""")

	test("every string, string array and plural of the resources is named in the app's code") {
		val sources = listOf("commonMain", "jvmMain", "webMain")
			.flatMap { sourceSet -> Path("src", sourceSet, "kotlin").walk().filter { it.extension == "kt" }.toList() }
		val named = sources.flatMap { file -> identifier.findAll(file.readText()).map { it.value }.toList() }.toSet()
		val resources =
			Res.allStringResources.keys + Res.allStringArrayResources.keys + Res.allPluralStringResources.keys

		sources.shouldNotBeEmpty()
		resources.filterNot { it in named }.sorted().shouldBeEmpty()
	}
})
