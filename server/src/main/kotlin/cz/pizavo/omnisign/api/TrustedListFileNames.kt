package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.api.model.responses.toResponse
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.shownUrl

/**
 * Names the files of the trusted lists of [config], the configuration a document was processed with, in the
 * warnings the server answers a client with, as the `/api/v1/config` endpoints name them: the certificate a
 * list is verified against and the file a list is read from by their names alone, since their directories
 * would only tell the client how the server's host is laid out.
 *
 * The warnings name both by their whole paths, which the server's own log keeps, and so do the desktop app
 * and the CLI, whose user has the files.
 */
internal class TrustedListFileNames(config: ResolvedConfig) {

	/** What the warnings write of each file whose name differs from it, with that name. */
	private val names: Map<String, String> =
		config.validation.customTrustedLists
			.zip(config.toResponse(resolvedProfileName = null).validation.customTrustedLists)
			.flatMap { (list, shown) -> list.writtenFiles().zip(shown.writtenFiles()) }
			.filter { (written, name) -> name.isNotBlank() && name != written }
			.toMap()

	/**
	 * Each of [names] where it stands whole in a warning: a longer path may hold it, and so may the URL of a
	 * public list. The longest is tried first, as a shorter one may be how it starts.
	 */
	private val writtenWhole: Regex? = names.keys.sortedByDescending { it.length }
		.joinToString("|") { Regex.escape(it) }
		.takeIf { it.isNotEmpty() }
		?.let { Regex("""(?<=^|[\s(])(?:$it)(?=$|[\s,:)])""") }

	/**
	 * [text] with the files named without their directories. Signing and extending put a warning about a
	 * trusted list into words before they return it, so a [LocalizableText.Literal] is searched as the
	 * arguments of a [LocalizableText.Keyed] are.
	 */
	fun shownIn(text: LocalizableText): LocalizableText = when (text) {
		is LocalizableText.Keyed -> text.copy(args = text.args.map { it.withNames() })
		is LocalizableText.Literal -> LocalizableText.Literal(text.value.withNames())
	}

	/** This text with each file it names whole by the name it is shown with. */
	private fun String.withNames(): String =
		writtenWhole?.replace(this) { names.getValue(it.value) } ?: this

	/** What a warning writes of this list's files: the certificate's path, and the list's own source. */
	private fun CustomTrustedListConfig.writtenFiles(): List<String> =
		listOf(signingCertPath.orEmpty(), shownUrl(source))
}

/**
 * These warnings of a document signed or extended with [config] as the server answers a client with them,
 * each file of a trusted list named without its directory ([TrustedListFileNames]).
 */
internal fun List<AnnotatedWarning>.withTrustedListFileNames(config: ResolvedConfig): List<AnnotatedWarning> {
	val fileNames = TrustedListFileNames(config)
	return map { it.copy(summary = fileNames.shownIn(it.summary)) }
}
