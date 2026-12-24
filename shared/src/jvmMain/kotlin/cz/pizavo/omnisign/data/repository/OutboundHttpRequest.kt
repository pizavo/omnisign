package cz.pizavo.omnisign.data.repository

/**
 * A request an [OutboundHttpClient] is to send.
 *
 * @property method The HTTP method, such as `GET`.
 * @property url The `http` or `https` URL, without a username and password in it, which the client refuses.
 * @property headers The headers in the order they are sent, by name and value, all but `Content-Length`, which the
 *   client adds from the [body].
 * @property body The body, or `null` for a request without one.
 * @property connectTimeoutMillis How long a connection to the server, or to the proxy on the way, may take to come
 *   about, in milliseconds.
 * @property responseTimeoutMillis How long the server, or the proxy on the way, may stay silent at any point after
 *   that, in milliseconds.
 * @property followsRedirects Whether the client follows a redirect, as every [ProxyAuthDataLoader] does: at most
 *   five, and none from `https` to `http`. Otherwise the redirect is the answer.
 */
class OutboundHttpRequest(
	val method: String,
	val url: String,
	val headers: List<Pair<String, String>> = emptyList(),
	val body: ByteArray? = null,
	val connectTimeoutMillis: Int,
	val responseTimeoutMillis: Int,
	val followsRedirects: Boolean = false,
)
