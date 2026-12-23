package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.auth.AuthChallenge
import org.apache.hc.client5.http.auth.AuthSchemeFactory
import org.apache.hc.client5.http.auth.ChallengeType
import org.apache.hc.client5.http.auth.StandardAuthScheme
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.client5.http.impl.auth.AuthChallengeParser
import org.apache.hc.client5.http.impl.auth.BasicSchemeFactory
import org.apache.hc.client5.http.impl.auth.BearerSchemeFactory
import org.apache.hc.client5.http.impl.auth.DigestSchemeFactory
import org.apache.hc.client5.http.impl.auth.NTLMSchemeFactory
import org.apache.hc.client5.http.impl.auth.ScramSchemeFactory
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.HttpHeaders
import org.apache.hc.core5.http.HttpResponse
import org.apache.hc.core5.http.ParseException
import org.apache.hc.core5.http.config.Lookup
import org.apache.hc.core5.http.config.RegistryBuilder
import org.apache.hc.core5.http.message.ParserCursor

/**
 * The schemes a server's challenge, such as a timestamp server's, is answered in, in the order they
 * are preferred: the ones HttpClient, and so DSS, uses for servers by default. They are named here
 * because HttpClient's default has changed before, and because `Negotiate` and `NTLM` must stay out:
 * a server a document names could otherwise ask for the user's Kerberos login.
 */
val SERVER_AUTH_SCHEMES: List<String> = listOf(
	StandardAuthScheme.BEARER,
	StandardAuthScheme.DIGEST,
	StandardAuthScheme.BASIC,
)

/**
 * The schemes a proxy's challenge is answered in, in the order they are preferred when the proxy
 * offers several. A proxy with a [login] gets it in the first scheme that takes it
 * ([ProxyLogin.schemes]), as somebody set it for that proxy, and `Negotiate`, with the operating
 * system's Kerberos login, comes last; one without a login, `null`, gets `Negotiate` alone.
 *
 * HttpClient tries no other scheme once a proxy has refused one. Were `Negotiate` first, a proxy that
 * refuses the Kerberos ticket would never be sent the login.
 */
fun proxyAuthSchemes(login: ProxyLogin?): List<String> = login?.schemes().orEmpty() + StandardAuthScheme.SPNEGO

/** Have the challenges of the proxy in the rest of the request answered in [schemes], in that order. */
fun HttpClientContext.answerProxyIn(schemes: List<String>) {
	requestConfig = RequestConfig.copy(requestConfigOrDefault).setProxyPreferredAuthSchemes(schemes).build()
}

/**
 * Whether this `407` goes on with a login that was sent in the scheme named [scheme], instead of
 * refusing it: for `NTLM` it carries the challenge the next message answers, and for `Digest` it says
 * that only the nonce was out of date.
 */
@Suppress("DEPRECATION")
fun HttpResponse.continuesProxyLogin(scheme: String): Boolean {
	val challenge = getHeaders(HttpHeaders.PROXY_AUTHENTICATE)
		.flatMap { proxyChallenges(it.value.orEmpty()) }
		.firstOrNull { it.schemeName.equals(scheme, ignoreCase = true) }
		?: return false
	return when {
		scheme.equals(StandardAuthScheme.NTLM, ignoreCase = true) -> !challenge.value.isNullOrEmpty()
		scheme.equals(StandardAuthScheme.DIGEST, ignoreCase = true) ->
			challenge.params.orEmpty().any { it.name.equals("stale", true) && it.value.equals("true", true) }
		else -> false
	}
}

/** The challenges the `Proxy-Authenticate` header [value] holds, or none when it cannot be read. */
private fun proxyChallenges(value: String): List<AuthChallenge> = try {
	AuthChallengeParser.INSTANCE.parse(ChallengeType.PROXY, value, ParserCursor(0, value.length))
} catch (_: ParseException) {
	emptyList()
}

/**
 * The authentication schemes a [ProxyAuthDataLoader]'s client knows: the four HttpClient enables
 * by default (`Basic`, `Digest`, `Bearer` and `SCRAM-SHA-256`), and `NTLM` and `Negotiate`, which
 * HttpClient 5.3 deprecated and no longer enables. Only a proxy's challenge is answered with the
 * last two: [proxyAuthSchemes] names them, and [SERVER_AUTH_SCHEMES] does not.
 *
 * @param kerberos Where `Negotiate` gets its Kerberos login and its GSS-API.
 */
@Suppress("DEPRECATION")
fun proxyAuthSchemeRegistry(kerberos: ProxyKerberos): Lookup<AuthSchemeFactory> =
	RegistryBuilder.create<AuthSchemeFactory>()
		.register(StandardAuthScheme.BASIC, BasicSchemeFactory.INSTANCE)
		.register(StandardAuthScheme.DIGEST, DigestSchemeFactory.INSTANCE)
		.register(StandardAuthScheme.BEARER, BearerSchemeFactory.INSTANCE)
		.register(StandardAuthScheme.SCRAM_SHA_256, ScramSchemeFactory.INSTANCE)
		.register(StandardAuthScheme.NTLM, NTLMSchemeFactory.INSTANCE)
		.register(StandardAuthScheme.SPNEGO, AuthSchemeFactory { ProxySpnegoScheme(kerberos) })
		.build()
