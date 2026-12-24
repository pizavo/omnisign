package cz.pizavo.omnisign.data.repository

import org.apache.hc.core5.http.HttpException

/**
 * A request failed because the server redirected it in a circle, or to something that is no address a request
 * can go to ([HttpsKeepingRedirectStrategy]).
 *
 * HttpClient's own errors quote the address. A server that redirects a request often repeats the request's
 * query in it, which can hold the key its owner logs in with, and only the configured address is hidden where
 * an error is shown. So the message names the server alone, and there is no cause, as that quotes the address,
 * too.
 *
 * @param server The host name of the server that redirected the request, or `null` when it is unknown.
 * @param isCircle Whether the request was redirected to where it had been redirected before.
 */
class UnusableRedirectException(server: String?, isCircle: Boolean) : HttpException(
	"The server ${server.orEmpty()} redirected the request " +
			if (isCircle) "in a circle" else "to an address that is not valid"
)
