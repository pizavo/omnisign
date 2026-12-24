package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.api.model.responses.toResponse
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.validation.ValidationReport

/**
 * This report as the server answers a client with it: its raw DSS reports name each trusted list of
 * [config], the configuration the document was validated with, as the `/api/v1/config` endpoints show
 * it, without the user information and the query of its URL or the directories of its file. Its warnings
 * and notices name the files of those lists without their directories too ([TrustedListFileNames]).
 *
 * DSS writes the address of every trusted list it used into its reports: as the whole text of the
 * diagnostic data's `Url` element, as the whole `URL` attribute of the detailed report, and there also at
 * the end of an `AdditionalInfo`, after a ` : ` such as that of `Trusted List : https://…` in every
 * language. An address is replaced only where it stands whole in one of these places, since another one
 * may start or end with it, such as the URL of a public list and the path of a file. The lists the EU
 * LOTL points to are public, so they stay as they are.
 */
internal fun ValidationReport.withShownTrustedListSources(config: ResolvedConfig): ValidationReport {
	val sources = config.validation.customTrustedLists.map { it.source }
	val shown = config.toResponse(resolvedProfileName = null).validation.customTrustedLists.map { it.source }
	val replacements = sources.zip(shown).flatMap { (source, shownSource) ->
		listOf(
			Regex("(?<=\")" + Regex.escape(source.escapedInAttribute()) + "(?=\")") to shownSource.escapedInAttribute(),
			Regex("(?<=>| : )" + Regex.escape(source.escapedInElement()) + "(?=<)") to shownSource.escapedInElement(),
		)
	}
	val fileNames = TrustedListFileNames(config)
	return copy(
		tlWarnings = tlWarnings.map(fileNames::shownIn),
		rawReports = rawReports.mapValues { (_, xml) ->
			replacements.fold(xml) { text, (source, shownSource) -> text.replace(source) { shownSource } }
		},
		notices = notices.map(fileNames::shownIn),
	)
}

/**
 * This text as JAXB writes it into the text of an element. A line break may end an address that
 * `signing.yml` holds as a block of text.
 */
private fun String.escapedInElement(): String =
	replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\r", "&#13;")

/** This text as JAXB writes it into the value of an attribute. */
private fun String.escapedInAttribute(): String =
	escapedInElement().replace("\"", "&quot;").replace("\n", "&#10;")
