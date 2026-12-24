package cz.pizavo.omnisign.ui.layout

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_add
import omnisign.composeapp.generated.resources.customtl_cert_label
import omnisign.composeapp.generated.resources.customtl_cert_unreadable
import omnisign.composeapp.generated.resources.customtl_name_label
import omnisign.composeapp.generated.resources.customtl_source_invalid
import omnisign.composeapp.generated.resources.customtl_source_label
import omnisign.composeapp.generated.resources.customtl_source_warning
import org.jetbrains.compose.resources.getString
import java.util.Locale
import kotlin.io.path.createFile
import kotlin.io.path.div

/**
 * UI tests for the add form of [CustomTrustedListsSection]: what it stores for a source typed as a
 * file path, how it refuses a source or a signing certificate that DSS could not use, which
 * sources it warns about, and that the example path of the certificate is in the app's language.
 */
@OptIn(ExperimentalTestApi::class)
class CustomTrustedListsSectionTest : FunSpec({

	/**
	 * Types [name], [source] and, when given, [certificate] into the add form and clicks Add, and
	 * returns the lists the section passed to `onAdd` and the messages it passed to `onError`.
	 */
	suspend fun add(
		name: String,
		source: String,
		certificate: String? = null,
	): Pair<List<CustomTrustedListConfig>, List<String>> {
		val nameLabel = getString(Res.string.customtl_name_label)
		val sourceLabel = getString(Res.string.customtl_source_label)
		val certificateLabel = getString(Res.string.customtl_cert_label)
		val addLabel = getString(Res.string.action_add)
		val added = mutableListOf<CustomTrustedListConfig>()
		val errors = mutableListOf<String>()
		runComposeUiTest {
			setContent {
				CustomTrustedListsSection(
					trustedLists = emptyList(),
					onAdd = { added += it },
					onRemove = {},
					onError = { errors += it },
				)
			}

			onNode(hasSetTextAction() and hasText(nameLabel)).performTextInput(name)
			onNode(hasSetTextAction() and hasText(sourceLabel)).performTextInput(source)
			certificate?.let { onNode(hasSetTextAction() and hasText(certificateLabel)).performTextInput(it) }
			onNodeWithText(addLabel).performClick()
		}
		return added to errors
	}

	/** Types [source] into the add form and returns whether the warning about the source shows. */
	suspend fun warnsAbout(source: String): Boolean {
		val sourceLabel = getString(Res.string.customtl_source_label)
		val warning = getString(Res.string.customtl_source_warning)
		var shown = false
		runComposeUiTest {
			setContent {
				CustomTrustedListsSection(trustedLists = emptyList(), onAdd = {}, onRemove = {}, onError = {})
			}

			onNode(hasSetTextAction() and hasText(sourceLabel)).performTextInput(source)
			shown = onAllNodesWithText(warning).fetchSemanticsNodes().isNotEmpty()
		}
		return shown
	}

	test("a source typed as an absolute file path is stored as its file URI") {
		val path = tempdir().toPath() / "corp.xml"

		val (added, errors) = add("Corp", path.toString())

		errors.shouldBeEmpty()
		added shouldBe listOf(CustomTrustedListConfig(name = "Corp", source = path.toUri().toString()))
	}

	test("a source DSS could not load is reported and nothing is added") {
		val (added, errors) = add("Corp", "tl/corp.xml")

		added.shouldBeEmpty()
		errors shouldBe listOf(getString(Res.string.customtl_source_invalid))
	}

	test("a signing certificate the app cannot read is reported and nothing is added") {
		val missing = (tempdir().toPath() / "signer.pem").toString()

		val (added, errors) = add("Corp", "https://tl.example.org/tl.xml", missing)

		added.shouldBeEmpty()
		errors shouldBe listOf(getString(Res.string.customtl_cert_unreadable, missing))
	}

	test("a URL with a readable signing certificate is stored as written") {
		val certificate = (tempdir().toPath() / "signer.pem").createFile().toString()

		val (added, errors) = add("Corp", "https://tl.example.org/tl.xml", certificate)

		errors.shouldBeEmpty()
		added shouldBe listOf(CustomTrustedListConfig("Corp", "https://tl.example.org/tl.xml", certificate))
	}

	test("the example path of a signing certificate is in the app's language") {
		val locale = Locale.getDefault()
		try {
			for ((tag, example) in listOf(
				"en" to "/path/to/tl-signer.pem",
				"cs" to "/cesta/k/podpisovemu-certifikatu.pem",
				"sk" to "/cesta/k/podpisovemu-certifikatu.pem",
			)) {
				Locale.setDefault(Locale.forLanguageTag(tag))
				val certificateLabel = getString(Res.string.customtl_cert_label)
				runComposeUiTest {
					setContent {
						CustomTrustedListsSection(trustedLists = emptyList(), onAdd = {}, onRemove = {}, onError = {})
					}

					onNode(hasSetTextAction() and hasText(certificateLabel)).performClick()
					waitForIdle()
					onNodeWithText(example).assertExists()
				}
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	test("the warning shows for a URL fetched without TLS, and not for HTTPS or a file path") {
		warnsAbout("http://tl.example.org/tl.xml").shouldBeTrue()
		warnsAbout("https://tl.example.org/tl.xml").shouldBeFalse()
		warnsAbout((tempdir().toPath() / "corp.xml").toString()).shouldBeFalse()
	}
})
