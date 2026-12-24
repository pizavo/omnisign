package cz.pizavo.omnisign.auth

import com.auth0.jwk.Jwk
import com.auth0.jwk.JwkException
import com.auth0.jwk.JwkProvider
import com.auth0.jwk.JwkProviderBuilder
import com.auth0.jwk.JwksHttpResponse
import com.auth0.jwk.NetworkException
import com.auth0.jwk.RateLimitReachedException
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.JWTVerificationException
import com.auth0.jwt.interfaces.Claim
import com.auth0.jwt.interfaces.DecodedJWT
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.SsoProviderPreset
import cz.pizavo.omnisign.data.repository.OutboundHttpClient
import cz.pizavo.omnisign.data.repository.OutboundHttpRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.net.URI
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.encoding.Base64
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * Verifies the OIDC `id_token` returned by an IdP alongside the access token on the
 * authorization-code callback.
 *
 * Defense in depth over the bare OAuth2 flow: even though OmniSign is a confidential
 * client (so a stolen authorization code is mostly inert without the client secret),
 * verifying the id_token cryptographically rather than blindly trusting whatever the
 * UserInfo endpoint returns means the IdP's signing key is the root of trust for
 * identity assertions. If an attacker proxies, caches, or substitutes the UserInfo
 * response (network MITM on the IdP side, malicious upstream HTTP cache, IdP
 * misconfiguration that exposes UserInfo without auth) the id_token still pins the
 * `sub` claim to whatever the IdP cryptographically signed.
 *
 * Verification steps (per [OpenID Connect Core §3.1.3.7](https://openid.net/specs/openid-connect-core-1_0.html#IDTokenValidation)):
 *
 * 1. **Signature** — id_token's `kid` header is looked up in the IdP's JWKS
 *    (URL from [OidcDiscoveryDocument.jwksUri]) and the resulting public key is used
 *    to verify the signature. Supported algorithms: RS256/RS384/RS512 and
 *    ES256/ES384/ES512. `none` and HMAC variants are rejected. A key whose JWKS entry
 *    names an `issuer`, as Entra ID's do, signs only for that issuer, and one whose `issuer`
 *    member is not a string signs for none.
 * 2. **`iss` claim** — must equal [OidcDiscoveryDocument.issuer] (the IdP's canonical
 *    issuer URL declared in its discovery document). Entra ID's multi-tenant documents
 *    (`common`, `organizations`) declare the template
 *    `https://login.microsoftonline.com/{tenantid}/v2.0` instead; the token's `tid` claim,
 *    which must be a GUID, takes the placeholder's place, so the token must name its own
 *    tenant as its issuer.
 * 3. **`aud` claim** — must contain [OidcProviderConfig.clientId]. An `azp` claim, which a
 *    token for several audiences must carry, must be a string naming that client too.
 * 4. **`exp` and `iat` claims** — must be present and not null, and `exp` in the future
 *    (30 seconds of clock skew allowed). java-jwt's date checks let a null date pass, so a
 *    null one is refused here.
 * 5. **`sub` claim** — must be present and not empty; returned to the caller for
 *    cross-checking against the UserInfo `sub` so any tampering of the UserInfo response is
 *    detected.
 *
 * The token's `email` claim and whether the token marks that address verified are returned
 * too: the `allowedEmailDomains` check prefers the address the IdP signed to UserInfo's (see
 * [VerifiedIdToken.emailVerified] and [withIdToken]).
 *
 * JWKS fetches are cached and rate-limited per JWKS URL via [JwkProviderBuilder]:
 * up to 10 keys held in memory for 1 hour, and up to 10 fetches at once with one more a
 * minute after that, each bounded by a 5-second connect and a 10-second read timeout. The fetch goes
 * through the server's outbound proxy as its other online requests do, so the keys come
 * from the IdP and never from the proxy ([OutboundHttpClient]). Keys roll naturally
 * as IdPs rotate signing keys without operator intervention, and a discovery document
 * that moves its `jwks_uri` is followed once [OidcDiscoveryService] refreshes it.
 *
 * @param discoveryService Used to resolve [OidcDiscoveryDocument.jwksUri] and
 *   [OidcDiscoveryDocument.issuer] for each provider on first verification.
 * @param jwkProviderFactory Builds the [JwkProvider] used to fetch the JWKS at a URL: the
 *   cached, rate-limited one of [defaultJwkProvider], or a stub in tests.
 */
class IdTokenVerifier(
    private val discoveryService: OidcDiscoveryService,
    private val jwkProviderFactory: (jwksUri: String) -> JwkProvider,
) {

    /**
     * One [JwkProvider] per JWKS URL, so providers that share a key set share its cache, and
     * a discovery document that moves its `jwks_uri` gets a provider for the new URL.
     */
    private val jwkProviders = ConcurrentHashMap<String, JwkProvider>()

    /**
     * Verify the id_token returned by [provider]'s authorization-code callback.
     *
     * @param provider OIDC provider configuration. Used to look up the discovery
     *   document and the expected audience ([OidcProviderConfig.clientId]).
     * @param idTokenString The raw `id_token` JWT string from
     *   `OAuthAccessTokenResponse.OAuth2.extraParameters["id_token"]`.
     * @return The verified id_token's [sub claim][VerifiedIdToken.subject], for
     *   cross-checking against UserInfo, and any `email` claim with whether the token marks
     *   it verified.
     * @throws IdTokenVerificationException on any verification failure. Each subtype
     *   identifies a specific failure mode; see [IdTokenVerificationException].
     */
    suspend fun verify(provider: OidcProviderConfig, idTokenString: String): VerifiedIdToken {
        val discovery = discoveryService.discover(provider)
        val jwkProvider = jwkProviders.computeIfAbsent(discovery.jwksUri) { jwkProviderFactory(it) }

        return withContext(Dispatchers.IO) {
            verifyBlocking(
                idTokenString = idTokenString,
                jwkProvider = jwkProvider,
                discoveryIssuer = discovery.issuer,
                expectedAudience = provider.clientId,
                preset = provider.preset,
            )
        }
    }

    /**
     * Blocking verification core. Called from [verify] inside [Dispatchers.IO] because
     * the underlying JWKS fetch and JWT verification calls are synchronous.
     *
     * The issuer the token must name is worked out before the signature is checked, from
     * the token's own `tid` when [discoveryIssuer] is Entra ID's tenant template. The check
     * then covers that `tid` too, so a token that names a tenant it was not signed for fails.
     *
     * Of two flags that disagree about the address, the one that says it is not verified
     * wins, so a token never vouches for more than every flag in it allows.
     *
     * @param discoveryIssuer The discovery document's `issuer`, possibly Entra ID's
     *   `{tenantid}` template.
     * @param preset The provider's preset; only a [SsoProviderPreset.MICROSOFT] token's
     *   `xms_edov` claim is read, since other IdPs give the name no meaning.
     */
    private fun verifyBlocking(
        idTokenString: String,
        jwkProvider: JwkProvider,
        discoveryIssuer: String,
        expectedAudience: String,
        preset: SsoProviderPreset?,
    ): VerifiedIdToken {
        val decoded = decode(idTokenString)

        val kid = decoded.keyId ?: throw IdTokenVerificationException.MissingKid()

        val jwk = try {
            jwkProvider.get(kid)
        } catch (e: JwkException) {
            throw IdTokenVerificationException.KeyNotFound(kid, e)
        }
        val publicKey = try {
            jwk.publicKey
        } catch (e: JwkException) {
            throw IdTokenVerificationException.KeyNotFound(kid, e)
        }

        val algorithm = algorithmFor(decoded.algorithm, publicKey)
        val expectedIssuer = withTenantOf(decoded, discoveryIssuer)

        try {
            JWT.require(algorithm)
                .withIssuer(expectedIssuer)
                .withAudience(expectedAudience)
                .withClaim("exp") { claim, _ -> !claim.isNull }
                .withClaim("iat") { claim, _ -> !claim.isNull }
                .acceptLeeway(CLOCK_SKEW_LEEWAY_SECONDS)
                .build()
                .verify(idTokenString)
        } catch (e: JWTVerificationException) {
            throw IdTokenVerificationException.VerificationFailed(
                "id_token failed verification: ${e.message ?: e::class.simpleName}",
                e,
            )
        }

        requireKeyIssuedFor(jwk, decoded)
        requireAuthorizedParty(decoded, expectedAudience)

        val subject = decoded.subject?.takeIf { it.isNotBlank() }
            ?: throw IdTokenVerificationException.ClaimInvalid("sub", "claim is missing or empty")
        val email = decoded.getClaim("email").asString()
        val domainOwnerVerified = if (preset == SsoProviderPreset.MICROSOFT) {
            decoded.getClaim("xms_edov").asVerificationFlag()
        } else {
            null
        }
        val emailVerified = listOfNotNull(
            decoded.getClaim("email_verified").asVerificationFlag(),
            domainOwnerVerified,
        ).minOrNull()

        logger.debug { "Verified id_token for sub='$subject' (iss=$expectedIssuer)" }
        return VerifiedIdToken(
            subject = subject,
            email = email,
            issuer = expectedIssuer,
            emailVerified = emailVerified,
            claims = decoded.payloadClaims(),
        )
    }

    /**
     * Decode [idTokenString] without verifying it.
     *
     * java-jwt decodes a token whose header or payload is the JSON value `null`, and throws a
     * [NullPointerException] only when something is read from it. Both are therefore looked into
     * here, and any exception means that the token is malformed.
     *
     * @throws IdTokenVerificationException.Malformed when the token is no JWT, or its header or
     *   payload no JSON object.
     */
    private fun decode(idTokenString: String): DecodedJWT = try {
        JWT.decode(idTokenString).also { token ->
            token.getHeaderClaim("kid")
            token.getClaim("sub")
        }
    } catch (e: Exception) {
        throw IdTokenVerificationException.Malformed(e)
    }

    /**
     * Fill Entra ID's tenant placeholder in [issuer] with the tenant [decoded] names.
     *
     * Entra ID's multi-tenant discovery documents (`common`, `organizations`), and the keys
     * they publish, name the issuer `https://login.microsoftonline.com/{tenantid}/v2.0`, where
     * the placeholder stands for the tenant of whoever signs in. As Microsoft's token
     * validation guide asks, the token's `tid` claim takes the placeholder's place, and it
     * must be a GUID, so it cannot reshape the URL. Any other issuer comes back unchanged.
     *
     * @param decoded The token, whose `tid` claim names its tenant.
     * @param issuer An issuer from a discovery document or a JWKS entry.
     * @return [issuer] with its placeholder filled in.
     * @throws IdTokenVerificationException.ClaimInvalid when [issuer] holds the placeholder
     *   and the token's `tid` is missing or is no GUID.
     */
    @OptIn(ExperimentalUuidApi::class)
    private fun withTenantOf(decoded: DecodedJWT, issuer: String): String {
        if (!issuer.contains(TENANT_ID_PLACEHOLDER)) return issuer
        val tenantId = decoded.getClaim("tid").asString()
            ?: throw IdTokenVerificationException.ClaimInvalid("tid", "claim is missing")
        if (Uuid.parseHexDashOrNull(tenantId) == null) {
            throw IdTokenVerificationException.ClaimInvalid("tid", "not a GUID")
        }
        return issuer.replace(TENANT_ID_PLACEHOLDER, tenantId)
    }

    /**
     * Refuse a token signed with a key that its JWKS keeps for another issuer.
     *
     * Entra ID's multi-tenant key sets mix keys for organisations' tenants, whose `issuer` is
     * the `{tenantid}` template, with keys for personal Microsoft accounts, whose `issuer`
     * names that one tenant. Microsoft asks relying parties to hold each key to its issuer,
     * so that a key published for one kind of account cannot vouch for the other. A key
     * whose entry has no `issuer` member, as most IdPs publish them, is not restricted. One
     * whose member is not a string, such as an array or `null`, signs for no issuer: reading
     * it as absent would lift the restriction it was meant to carry.
     *
     * @param jwk The JWKS entry whose key verified the signature.
     * @param decoded The verified token.
     * @throws IdTokenVerificationException.ClaimInvalid when the key's `issuer` member is not
     *   a string, or the issuer it names, its placeholder filled with the token's tenant, is
     *   not the token's `iss`.
     */
    private fun requireKeyIssuedFor(jwk: Jwk, decoded: DecodedJWT) {
        val attributes = jwk.additionalAttributes.orEmpty()
        if (JWK_ISSUER_ATTRIBUTE !in attributes) return
        val keyIssuer = attributes[JWK_ISSUER_ATTRIBUTE] as? String
            ?: throw IdTokenVerificationException.ClaimInvalid(
                "iss",
                "the signing key '${jwk.id}' names its issuer in a member that is not a string",
            )
        if (withTenantOf(decoded, keyIssuer) != decoded.issuer) {
            throw IdTokenVerificationException.ClaimInvalid(
                "iss",
                "the signing key '${jwk.id}' signs only for the issuer '$keyIssuer'",
            )
        }
    }

    /**
     * Check the `azp` (authorized party) claim as OpenID Connect Core §3.1.3.7 asks: a token
     * for several audiences must carry it, and when present it must name this client.
     *
     * Only an absent claim counts as absent. One that is present but not a string, such as an
     * array or `null`, names no client, so it is refused rather than read as missing.
     *
     * @param decoded The verified token.
     * @param clientId This server's client ID at the IdP.
     * @throws IdTokenVerificationException.ClaimInvalid when `azp` is anything but this
     *   client's ID, or is missing from a token for several audiences.
     */
    private fun requireAuthorizedParty(decoded: DecodedJWT, clientId: String) {
        val authorizedParty = decoded.getClaim("azp")
        if (authorizedParty.isMissing) {
            if (decoded.audience.orEmpty().size > 1) {
                throw IdTokenVerificationException.ClaimInvalid(
                    "azp",
                    "claim is missing from a token for several audiences",
                )
            }
        } else if (authorizedParty.asString() != clientId) {
            throw IdTokenVerificationException.ClaimInvalid("azp", "does not name this client")
        }
    }

    /**
     * Build the Auth0 [Algorithm] instance matching the JWS `alg` header value, paired
     * with the public key resolved from JWKS.
     *
     * Only RSA and ECDSA families are accepted. HMAC variants are inappropriate for
     * cross-party signing (would require a shared secret with the IdP) and `none` is
     * a well-known JWT-attack vector.
     */
    private fun algorithmFor(algName: String, publicKey: PublicKey): Algorithm = when (algName) {
        "RS256" -> Algorithm.RSA256(publicKey as RSAPublicKey, null)
        "RS384" -> Algorithm.RSA384(publicKey as RSAPublicKey, null)
        "RS512" -> Algorithm.RSA512(publicKey as RSAPublicKey, null)
        "ES256" -> Algorithm.ECDSA256(publicKey as ECPublicKey, null)
        "ES384" -> Algorithm.ECDSA384(publicKey as ECPublicKey, null)
        "ES512" -> Algorithm.ECDSA512(publicKey as ECPublicKey, null)
        else -> throw IdTokenVerificationException.UnsupportedAlgorithm(algName)
    }

    companion object {
        /**
         * Allowed clock skew, in seconds, when validating `exp` / `nbf` / `iat`. 30
         * seconds is a conservative value that accommodates ordinary NTP drift between
         * IdPs and OmniSign without opening a meaningful replay window.
         */
        const val CLOCK_SKEW_LEEWAY_SECONDS = 30L

        /**
         * The placeholder Entra ID's multi-tenant discovery documents and keys put in an
         * issuer for the tenant of whoever signs in, spelled as they spell it.
         */
        private const val TENANT_ID_PLACEHOLDER = "{tenantid}"

        /** The JWKS entry member in which Entra ID names the issuer a key signs for. */
        private const val JWK_ISSUER_ATTRIBUTE = "issuer"

        /** Default cache size for [JwkProviderBuilder]. */
        private const val JWKS_CACHE_SIZE = 10L

        /** Default cache TTL for [JwkProviderBuilder]. */
        private const val JWKS_CACHE_TTL_HOURS = 1L

        /** Default rate-limit bucket size for [JwkProviderBuilder]: how many fetches may follow one another. */
        private const val JWKS_RATE_LIMIT_BUCKET = 10L

        /** Default rate-limit refill for [JwkProviderBuilder]: how many more fetches each minute allows. */
        private const val JWKS_RATE_LIMIT_PER_MINUTE = 1L

        /**
         * Default connect timeout, in milliseconds, of a JWKS fetch. Matches the connect
         * timeout of the HTTP client that serves the other IdP calls (see
         * [cz.pizavo.omnisign.di.serverModule]).
         */
        private const val JWKS_CONNECT_TIMEOUT_MS = 5_000

        /**
         * Default read timeout, in milliseconds, of a JWKS fetch: how long the response may
         * stall before the fetch gives up. Matches the socket timeout of the HTTP client that
         * serves the other IdP calls (see [cz.pizavo.omnisign.di.serverModule]).
         */
        private const val JWKS_READ_TIMEOUT_MS = 10_000

        /**
         * Construct the default cached + rate-limited [JwkProvider] for a given JWKS URL.
         *
         * Up to [JWKS_CACHE_SIZE] keys are held in memory for [JWKS_CACHE_TTL_HOURS]
         * hour(s). Of the fetches that miss the cache, [JWKS_RATE_LIMIT_BUCKET] may follow
         * one another at once and [JWKS_RATE_LIMIT_PER_MINUTE] more each minute after that,
         * so a malformed token referencing an unknown `kid` cannot trigger a DoS against the
         * IdP's JWKS endpoint. While that limit lets no fetch through, a key fails with what
         * the last fetch failed with, if it did, since that is why the key is not known: a
         * login still counts as stopped at the outbound proxy when the proxy was the cause.
         *
         * A fetch that cannot connect within [connectTimeoutMillis], or whose response
         * stalls for [readTimeoutMillis], fails with a [JwkException], which
         * [IdTokenVerifier.verify] reports as [IdTokenVerificationException.KeyNotFound].
         * Without these bounds an IdP that accepts the connection but never answers would
         * hold the login request, and the thread verifying it, forever.
         *
         * @param jwksUri The discovery document's `jwks_uri`.
         * @param client Sends the fetch, through the server's outbound proxy where it has one.
         * @param connectTimeoutMillis Connect timeout of a JWKS fetch, in milliseconds.
         * @param readTimeoutMillis Read timeout of a JWKS fetch, in milliseconds.
         */
        fun defaultJwkProvider(
            jwksUri: String,
            client: OutboundHttpClient,
            connectTimeoutMillis: Int = JWKS_CONNECT_TIMEOUT_MS,
            readTimeoutMillis: Int = JWKS_READ_TIMEOUT_MS,
        ): JwkProvider {
            val lastFailure = AtomicReference<IOException>()
            val provider = JwkProviderBuilder(URI(jwksUri).toURL())
                .cached(JWKS_CACHE_SIZE, JWKS_CACHE_TTL_HOURS, TimeUnit.HOURS)
                .rateLimited(JWKS_RATE_LIMIT_BUCKET, JWKS_RATE_LIMIT_PER_MINUTE, TimeUnit.MINUTES)
                .httpClient { url ->
                    val request = OutboundHttpRequest(
                        method = "GET",
                        url = url.toString(),
                        headers = listOf("Accept" to "application/json"),
                        connectTimeoutMillis = connectTimeoutMillis,
                        responseTimeoutMillis = readTimeoutMillis,
                        followsRedirects = true,
                    )
                    try {
                        fetchKeySet(client, request).also { lastFailure.set(null) }
                    } catch (e: IOException) {
                        lastFailure.set(e)
                        throw e
                    }
                }
                .build()
            return JwkProvider { kid ->
                try {
                    provider.get(kid)
                } catch (e: RateLimitReachedException) {
                    throw lastFailure.get()?.let { NetworkException("${e.message} The last fetch failed", it) } ?: e
                }
            }
        }

        /**
         * Fetch a JWKS with [request], sent by [client].
         *
         * @throws IOException when no answer comes, or one whose status is no success.
         */
        private fun fetchKeySet(client: OutboundHttpClient, request: OutboundHttpRequest): JwksHttpResponse {
            val answer = client.newCall(request).execute()
            if (answer.status !in 200..299) throw IOException("The JWKS endpoint answered with HTTP ${answer.status}")
            return JwksHttpResponse(answer.body.decodeToString())
        }
    }
}

/**
 * Read this claim as a verification flag: a JSON boolean, or the string `"true"` or `"false"`
 * in any case, as Amazon Cognito and Sign in with Apple send it.
 *
 * A claim that is present but none of these, such as `0` or `"no"`, counts as `false`: the
 * IdP said something about the address, and only a recognisable yes may vouch for it.
 *
 * @return The flag, or `null` when the claim is absent or JSON `null`.
 */
private fun Claim.asVerificationFlag(): Boolean? {
    if (isMissing || isNull) return null
    return asBoolean() ?: asString()?.lowercase()?.toBooleanStrictOrNull() ?: false
}

/**
 * Read every claim of this token from its payload, the JSON object the signature covers.
 */
private fun DecodedJWT.payloadClaims(): JsonObject =
    Json.parseToJsonElement(
        Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(payload).decodeToString(),
    ).jsonObject
