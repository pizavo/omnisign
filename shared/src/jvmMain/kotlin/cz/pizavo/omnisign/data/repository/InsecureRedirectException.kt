package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.utils.URIUtils
import org.apache.hc.core5.http.HttpException
import java.net.URI

/**
 * A request to an `https` server failed because the server redirected it to an address that is not
 * `https` ([HttpsKeepingRedirectStrategy]). The message names the server and the scheme, host and port it
 * redirected to. The rest of that address may hold what only its owner should read, so it is left out.
 *
 * @param server The host name of the server that redirected the request, or `null` when it is unknown.
 * @param location Where it redirected the request to.
 */
class InsecureRedirectException(server: String?, location: URI) : HttpException(
	"The server ${server.orEmpty()} redirected the https request to " +
			"${URIUtils.extractHost(location) ?: location.scheme}, where it would travel unencrypted, " +
			"so it was not sent there"
)
