package cz.pizavo.omnisign.data.preferences

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.file.replaceFileContents
import cz.pizavo.omnisign.data.repository.appConfigDirectory
import cz.pizavo.omnisign.data.repository.failureDetails
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.FormatPreferences
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

private val logger = KotlinLogging.logger {}

private val json = Json {
	prettyPrint = true
	ignoreUnknownKeys = true
}

/** Resolves the `preferences/format.json` path under the application configuration directory. */
private val formatPreferencesPath: Path by lazy {
	appConfigDirectory().resolve("preferences").resolve("format.json")
}

/**
 * Reads the persisted cross-surface [FormatPreferences], or `null` when no preference has been saved
 * yet (the file does not exist) or it cannot be read.
 */
fun loadFormatPreferencesOrNull(): FormatPreferences? = try {
	if (!formatPreferencesPath.exists()) null
	else json.decodeFromString(FormatPreferences.serializer(), formatPreferencesPath.readText())
} catch (e: Exception) {
	logger.warn(e) { "Failed to load format preferences from $formatPreferencesPath" }
	null
}

/**
 * Reads the persisted [FormatPreferences], falling back to the defaults when none have been saved.
 *
 * Convenient for read-only consumers — such as the CLI's date output — that always need a usable
 * value regardless of whether the user has chosen a format.
 */
fun loadFormatPreferences(): FormatPreferences = loadFormatPreferencesOrNull() ?: FormatPreferences()

/**
 * Persists [preferences] to `preferences/format.json`, creating the directory if necessary.
 *
 * This is the single on-disk source of truth shared by the desktop GUI and the CLI, so a format set
 * through either surface is read by the other. The file is replaced in one step
 * ([replaceFileContents]), so a write cut short, by a full disk for example, leaves the preferences
 * it held before rather than a truncated file that would load as the defaults.
 *
 * @return [Unit] once the preferences are saved, or a [ConfigurationError.SaveFailed] naming the file
 *   when they cannot be, the file then left as it was. Nothing is logged: the caller reports it.
 */
fun saveFormatPreferences(preferences: FormatPreferences): OperationResult<Unit> =
	saveFormatPreferences(preferences, formatPreferencesPath)

/**
 * [saveFormatPreferences] into the file at [path] instead of `preferences/format.json`, which lets the
 * specs save into a directory of their own.
 *
 * @param preferences The preferences to save.
 * @param path The file to save them in.
 * @return [Unit] once the preferences are saved, or a [ConfigurationError.SaveFailed] naming [path] when
 *   they cannot be.
 */
internal fun saveFormatPreferences(preferences: FormatPreferences, path: Path): OperationResult<Unit> = try {
	replaceFileContents(path, json.encodeToString(FormatPreferences.serializer(), preferences).encodeToByteArray())
	Unit.right()
} catch (e: Exception) {
	ConfigurationError.SaveFailed(
		text = LocalizableText.Literal("Could not save the format preferences to $path"),
		details = e.failureDetails(),
		cause = e,
	).left()
}
