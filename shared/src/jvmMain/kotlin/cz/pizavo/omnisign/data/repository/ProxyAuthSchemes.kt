package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.auth.AuthSchemeFactory
import org.apache.hc.client5.http.auth.StandardAuthScheme
import org.apache.hc.client5.http.impl.auth.BasicSchemeFactory
import org.apache.hc.client5.http.impl.auth.BearerSchemeFactory
import org.apache.hc.client5.http.impl.auth.DigestSchemeFactory
import org.apache.hc.client5.http.impl.auth.NTLMSchemeFactory
import org.apache.hc.client5.http.impl.auth.ScramSchemeFactory
import org.apache.hc.core5.http.config.Lookup
import org.apache.hc.core5.http.config.RegistryBuilder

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
