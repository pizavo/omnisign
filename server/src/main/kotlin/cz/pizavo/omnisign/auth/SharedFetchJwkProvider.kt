package cz.pizavo.omnisign.auth

import arrow.core.Either
import arrow.core.getOrElse
import com.auth0.jwk.Jwk
import com.auth0.jwk.JwkProvider
import com.auth0.jwk.JwksHttpClient
import com.auth0.jwk.JwksHttpResponse
import com.auth0.jwk.NetworkException
import com.auth0.jwk.RateLimitReachedException
import java.io.IOException
import java.net.URL

/**
 * A [JwkProvider] in which one fetch of the key set serves every sign-in that has been waiting since before the fetch
 * ended, whichever key it needs.
 *
 * jwks-rsa lets only the sign-ins that need the same key share a fetch. The others fetch the key set one after
 * another, each once the one before is over, so with a slow identity provider the last of them would wait for all of
 * those fetches. Here they take what the first one brought, or fail as it did.
 *
 * While the rate limit lets no fetch through, a key fails with what the last fetch failed with, if it did, since that
 * is why the key is not known: a login still counts as stopped at the outbound proxy when the proxy was the cause.
 *
 * @param download Gets the key set from its URL.
 * @param lookUp Builds the provider that finds a key in what the [JwksHttpClient] it is given gets. It has to run one
 *   fetch at a time, on the thread that asks for the key, as those of jwks-rsa do.
 */
class SharedFetchJwkProvider(
    private val download: (url: URL) -> JwksHttpResponse,
    lookUp: (JwksHttpClient) -> JwkProvider,
) : JwkProvider {

    /** What became of the last fetch, or `null` before the first. */
    @Volatile
    private var latest: Either<IOException, JwksHttpResponse>? = null

    /** What [latest] was when the thread asked for its key, which is too old to serve it. */
    private val known = ThreadLocal<Either<IOException, JwksHttpResponse>?>()

    private val keys = lookUp(JwksHttpClient(::fetch))

    override fun get(keyId: String?): Jwk {
        known.set(latest)
        try {
            return keys.get(keyId)
        } catch (e: RateLimitReachedException) {
            throw latest?.leftOrNull()?.let { NetworkException("${e.message} The last fetch failed", it) } ?: e
        } finally {
            known.remove()
        }
    }

    /** What the last fetch brought when it ended after this thread asked for its key, and else a new one. */
    private fun fetch(url: URL): JwksHttpResponse {
        val shared = latest?.takeIf { it !== known.get() }
        return (shared ?: Either.catchOrThrow<IOException, _> { download(url) }.also { latest = it })
            .getOrElse { throw it }
    }
}
