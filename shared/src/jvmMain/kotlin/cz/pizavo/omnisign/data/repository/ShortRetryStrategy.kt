package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy
import org.apache.hc.core5.http.HttpResponse
import org.apache.hc.core5.http.protocol.HttpContext
import kotlin.time.Duration

/**
 * The retry strategy of every [ProxyAuthDataLoader]: HttpClient's own, except that a server cannot say how long
 * the caller waits.
 *
 * HttpClient sends a request that was answered with `429` or `503` once more, after the pause the answer's
 * `Retry-After` header asks for, or a second without one. It makes that pause however long it is, and none of
 * its timeouts covers it, so an answer could hold up an operation for as long as the server likes. This
 * strategy leaves the second try out when the pause would be longer than [longestPause]. The answer then counts
 * as the failure it is.
 *
 * @property longestPause The longest pause before a second try.
 */
class ShortRetryStrategy(private val longestPause: Duration) : DefaultHttpRequestRetryStrategy() {

	/** Whether HttpClient's own strategy tries again after [response], and soon enough. */
	override fun retryRequest(response: HttpResponse, execCount: Int, context: HttpContext?): Boolean =
		super.retryRequest(response, execCount, context) &&
				getRetryInterval(response, execCount, context).toMilliseconds() <= longestPause.inWholeMilliseconds
}
