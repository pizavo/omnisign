package cz.pizavo.omnisign.domain.model.config

/**
 * A layer of the configuration that [ResolvedConfig.resolve] merges, for a message that says which of
 * them set something.
 *
 * The arguments of a [cz.pizavo.omnisign.domain.model.text.LocalizableText.Keyed] message are strings,
 * so a message names layers with their [phrase] in English, which the CLI, the server and the logs show
 * as it is. A frontend that translates the message reads the layers back with [fromPhrase] and names
 * them in the user's language.
 *
 * @property english The layer's name in an English message, such as "selected in global config".
 */
enum class ConfigLayer(val english: String) {
	/** The settings that apply whatever profile is active. */
	GLOBAL("global config"),

	/** The profile the operation runs under. */
	PROFILE("profile config"),

	/** What was chosen for the one operation, as with a CLI option. */
	OPERATION("operation overrides");

	companion object {
		private const val SEPARATOR = " and "

		/** The English names of [layers] in their order, joined with "and". */
		fun phrase(layers: List<ConfigLayer>): String = layers.joinToString(SEPARATOR) { it.english }

		/** The layers that [phrase] was made from, or `null` when [text] is not such a phrase. */
		fun fromPhrase(text: String): List<ConfigLayer>? =
			text.split(SEPARATOR).map { name -> entries.firstOrNull { it.english == name } ?: return null }
	}
}
