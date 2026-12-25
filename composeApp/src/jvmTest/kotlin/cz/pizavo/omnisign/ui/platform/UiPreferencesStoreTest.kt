package cz.pizavo.omnisign.ui.platform

import cz.pizavo.omnisign.data.file.replaceFileContents
import cz.pizavo.omnisign.ui.model.UiPreferences
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * Verifies how [writeUiPreferences] keeps the theme, the language and the title-bar choice in a file, here one in a
 * temporary directory: it replaces the file through [replaceFileContents], so a write that fails part way leaves
 * the choices the file held, where a file cut short would load as the defaults.
 */
class UiPreferencesStoreTest : FunSpec({

	val directory = tempdir().toPath()

	/** The preferences [file] holds. */
	fun savedIn(file: Path): UiPreferences = Json.decodeFromString(UiPreferences.serializer(), file.readText())

	test("writes the preferences, creating the directories the file needs, and replaces the ones it holds") {
		val file = directory.resolve("new/preferences/ui.json")

		for (preferences in listOf(UiPreferences(isDark = true, languageTag = "cs"), UiPreferences(isDark = false))) {
			writeUiPreferences(preferences, file) shouldBe true

			savedIn(file) shouldBe preferences
		}
	}

	test("a write that fails, as on a full disk, says so and leaves the preferences the file holds") {
		val file = directory.resolve("ui.json")
		val held = UiPreferences(isDark = true, languageTag = "cs", useNativeTitleBar = true)
		writeUiPreferences(held, file)

		mockkStatic("cz.pizavo.omnisign.data.file.FileReplacementKt")
		try {
			every { replaceFileContents(any(), any()) } throws IOException("There is not enough space on the disk")
			writeUiPreferences(UiPreferences(isDark = false), file) shouldBe false
			verify(exactly = 1) { replaceFileContents(file, any()) }
		} finally {
			unmockkStatic("cz.pizavo.omnisign.data.file.FileReplacementKt")
		}

		savedIn(file) shouldBe held
	}
})
