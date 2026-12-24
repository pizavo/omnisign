package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.impl.DefaultRedirectStrategy
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.client5.http.utils.URIUtils
import org.apache.hc.core5.http.HttpException
import org.apache.hc.core5.http.HttpRequest
import org.apache.hc.core5.http.HttpResponse
import org.apache.hc.core5.http.protocol.HttpContext
import java.net.URI

/**
 * Follows the redirects HttpClient follows, except those that would take a request from `https` to
 * `http`, which end it with an [InsecureRedirectException].
 *
 * Whoever configured an `https` address counts on the server at its end being the one that answers, and
 * on nobody reading the request on its way. After such a redirect neither holds. A redirect from `http` to
 * `https`, or between two `https` addresses, is followed.
 *
 * A redirect that HttpClient would refuse ends the request here already, with an [UnusableRedirectException],
 * which shows nothing of its address.
 */
class HttpsKeepingRedirectStrategy : DefaultRedirectStrategy() {

	override fun getLocationURI(request: HttpRequest, response: HttpResponse, context: HttpContext): URI {
		val server = request.authority?.hostName
		val location = try {
			super.getLocationURI(request, response, context)
		} catch (_: HttpException) {
			throw UnusableRedirectException(server, isCircle = false)
		} catch (_: IllegalArgumentException) {
			throw UnusableRedirectException(server, isCircle = false)
		}
		if (request.scheme.isHttps() && !location.scheme.isHttps()) throw InsecureRedirectException(server, location)
		if (URIUtils.extractHost(location) == null) throw UnusableRedirectException(server, isCircle = false)
		if (HttpClientContext.cast(context).redirectLocations.contains(location)) {
			throw UnusableRedirectException(server, isCircle = true)
		}
		return location
	}

	/** Whether this is the scheme `https`, in whatever case. */
	private fun String?.isHttps(): Boolean = equals("https", ignoreCase = true)
}
