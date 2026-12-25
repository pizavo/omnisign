package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.text.LEFT_OUT_OF_URL
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.text.shownUrl
import cz.pizavo.omnisign.domain.model.text.withShownUrl
import eu.europa.esig.dss.model.job.InfoRecord
import eu.europa.esig.dss.model.job.ValidationInfoRecord
import eu.europa.esig.dss.model.tsl.LOTLInfo
import eu.europa.esig.dss.model.tsl.TLInfo
import eu.europa.esig.dss.model.tsl.TLValidationJobSummary
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.validation.job.sync.SynchronizationStrategy

/**
 * A URL inside a message. A white space, a quotation mark or a bracket ends it, except the brackets around an IPv6
 * address.
 */
private val URL_IN_MESSAGE =
	Regex("""[A-Za-z][A-Za-z0-9+.-]*://[^\s\[\]'"<>]*(\[[0-9A-Fa-f:.%]+\])?[^\s\[\]'"<>]*""")

/**
 * Why the refresh that produced [summary] did not refresh its source, for the log and the CLI, or `null` when the
 * lists its job was given were downloaded, verified and read.
 *
 * Only those lists count, the EU LOTL or a custom list, not the ones a list of trusted lists points to, which
 * leave their source refreshed. The first of them that failed tells the reason: DSS records why a list could
 * not be downloaded, be it the server's answer, the proxy or the cache ([TrustedListCacheLoader]), why its
 * signature did not verify, and why its content could not be read.
 *
 * @param strategy The synchronization strategy of the job that produced [summary].
 */
internal fun trustedListFailureReason(
	summary: TLValidationJobSummary,
	strategy: SynchronizationStrategy<TLInfo, LOTLInfo>,
): String? =
	summary.lotlInfos.firstNotNullOfOrNull { it.failureReason(strategy.canBeSynchronized(it)) }
		?: summary.otherTLInfos.firstNotNullOfOrNull { it.failureReason(strategy.canBeSynchronized(it)) }

/** Why the list this describes cannot be used, given whether its signature is [verified], or `null` when it can. */
private fun TLInfo.failureReason(verified: Boolean): String? = when {
	downloadCacheInfo.isError || !downloadCacheInfo.isResultExist ->
		downloadCacheInfo.exceptionMessage?.let { shownFailure(it, url) } ?: "it could not be downloaded"
	!verified ->
		"its signature could not be verified" + (validationCacheInfo.message(url) ?: validationCacheInfo.verdict())
	parsingCacheInfo?.isResultExist != true ->
		"its content could not be read as a trusted list" + parsingCacheInfo.message(url).orEmpty()
	else -> null
}

/** The message of the failure this record of the list at [url] holds, in parentheses, or `null` without one. */
private fun InfoRecord?.message(url: String): String? =
	this?.exceptionMessage?.let { " (${shownFailure(it, url)})" }

/** What DSS made of a list's signature, in parentheses, or nothing when it did not get so far. */
private fun ValidationInfoRecord?.verdict(): String =
	listOfNotNull(this?.indication, this?.subIndication)
		.ifEmpty { return "" }
		.joinToString(prefix = " (", postfix = ")")

/**
 * [message], which a failure to load the list at [url] gave, as the log and the CLI may show it: on one line, and
 * without the credentials an address may hold.
 *
 * Every address in it is written as [shownUrl] writes it, that of the list ([withShownUrl]) and any other, such as
 * the one a server redirected the download to. The name of the list's cached copy, which spells the whole address,
 * is left out too when the address holds something [shownUrl] leaves out.
 */
internal fun shownFailure(message: String, url: String): String {
	val withoutCopy =
		if (shownUrl(url) == url) message
		else message.replace(DSSUtils.getNormalizedString(url), LEFT_OUT_OF_URL, ignoreCase = true)
	return shownInReport(withShownUrl(withoutCopy, url).replace(URL_IN_MESSAGE) { shownUrl(it.value) })
}
