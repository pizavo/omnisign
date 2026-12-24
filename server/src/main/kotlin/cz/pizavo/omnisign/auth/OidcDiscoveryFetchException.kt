package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.domain.model.text.shownUrl

/**
 * The discovery document of an OIDC provider could not be fetched from a URL that holds what a log must not
 * show. It stands in for the exception of the HTTP client, whose message often holds the whole URL, and is
 * thrown and logged in its place.
 */
class OidcDiscoveryFetchException(message: String) : Exception(message)

/**
 * [failure], raised while the document at [url] was fetched, as it may be thrown and logged: as it is when
 * [shownUrl] shows the whole of [url], and otherwise as an [OidcDiscoveryFetchException] that names the URL
 * as [shownUrl] shows it and the kind of [failure]. The message of [failure] follows only when it holds no
 * URL, and not where no more than the scheme of [url] is shown, as it may then name the host the request
 * went to, a part of the credentials.
 */
internal fun discoveryFailure(url: String, failure: Exception): Exception {
	val shown = shownUrl(url)
	if (shown == url) return failure
	val reason = failure.message?.takeUnless { "://" in it || shown.endsWith("://...") }
	return OidcDiscoveryFetchException(
		"The OIDC discovery document could not be fetched from $shown: ${failure::class.simpleName}" +
			reason?.let { " ($it)" }.orEmpty(),
	)
}
