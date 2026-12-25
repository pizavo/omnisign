package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.SsoProviderPreset
import cz.pizavo.omnisign.data.repository.OutboundProxyException
import cz.pizavo.omnisign.domain.model.text.shownUrl
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Clock

private val logger = KotlinLogging.logger {}

/**
 * Fetches user identity claims from an OIDC `/userinfo` endpoint or the GitHub user API
 * using the access token obtained during the OAuth2 authorization-code flow.
 *
 * Claims are returned as a raw [JsonObject] so that both standard principal fields and
 * provider-specific attributes (e.g. `schac_home_organization`, `eduperson_scoped_affiliation`)
 * are available for post-login filtering via [areRequiredClaimsSatisfied]. The service also
 * reports whether the IdP vouches for the user's address, which a concrete
 * `allowedEmailDomains` list requires (see [isEmailVerificationAccepted]): from the UserInfo
 * `email_verified` claim, or for GitHub, whose user API reports only the public profile address
 * and no such claim, from the account's email list, which holds every address with its flag.
 *
 * @param httpClient Ktor [HttpClient] used for outbound HTTP requests.
 */
class OidcUserInfoService(private val httpClient: HttpClient) {

    /**
     * Fetch the raw claims [JsonObject] from [userInfoUrl] using the supplied [accessToken].
     *
     * Only a success is an answer about the user. The body of an error is often a JSON object as well,
     * but one that describes the error, so its members are never read as claims.
     *
     * @param userInfoUrl The IdP's UserInfo endpoint URL.
     * @param accessToken OAuth2 / OIDC access token.
     * @return Raw claims as a [JsonObject].
     * @throws IllegalStateException when the endpoint answers with any status but a success. The
     *   message names the status and leaves the body out.
     */
    suspend fun fetchRawClaims(userInfoUrl: String, accessToken: String): JsonObject {
        logger.debug { "Fetching user info from ${shownUrl(userInfoUrl)}" }
        val response = httpClient.get(userInfoUrl) {
            bearerAuth(accessToken)
            accept(ContentType.Application.Json)
        }
        check(response.status.isSuccess()) { "The user-info endpoint answered with HTTP ${response.status.value}" }
        return response.body()
    }

    /**
     * Map a raw claims [JsonObject] to an [AuthenticatedPrincipal] for the given provider.
     *
     * Subject: `sub`, which OpenID Connect requires of every provider. GitHub does not speak it,
     *   and its user API sends no `sub`, so for [SsoProviderPreset.GITHUB] alone `id` (the numeric
     *   account ID) and then `login` (the username) stand in for it. From any other provider an
     *   `id` may name anything, such as the request it answers, and is never taken for the user.
     *   A subject is mandatory — it is the load-bearing identity for every downstream
     *   consumer (JWT subject, refresh-token lookup, the cross-check against the id_token's
     *   `sub`). An empty one identifies nobody and counts as missing, and without one the
     *   principal cannot be constructed.
     * Email: `email` claim only; `null` when the IdP does not supply one. Nothing else stands
     *   in for it: a GitHub `login` such as `"octocat"` is no address, and passed off as one
     *   it would reach the JWT, the refresh-token store, and the logs. Downstream consumers
     *   decide explicitly what a missing address means (see [AuthenticatedPrincipal.email]
     *   and [isEmailDomainAllowed]).
     * Display name resolution order: `name` → `preferred_username` → `login`. One of more than
     *   [MAX_DISPLAY_NAME_LENGTH] characters is shortened (see [shortenedDisplayName]).
     *
     * @param claims Raw claims from the IdP's UserInfo endpoint, or of its verified id_token.
     * @param provider The provider that produced the claims.
     * @return Populated [AuthenticatedPrincipal]; [AuthenticatedPrincipal.email] may be
     *   `null` when the IdP does not supply an `email` claim.
     * @throws IllegalStateException if no usable subject claim is found.
     */
    fun toPrincipal(claims: JsonObject, provider: OidcProviderConfig): AuthenticatedPrincipal {
        val subjectClaims = if (provider.preset == SsoProviderPreset.GITHUB) GITHUB_SUBJECT_CLAIMS else SUBJECT_CLAIMS
        val userId = subjectClaims.firstNotNullOfOrNull { name -> claims.string(name)?.takeIf { it.isNotBlank() } }
            ?: error("No subject claim found in user-info response from provider '${provider.name}'")
        val displayName = claims.string("name") ?: claims.string("preferred_username") ?: claims.string("login")

        return AuthenticatedPrincipal(
            userId = userId,
            email = claims.string("email"),
            displayName = displayName?.shortenedDisplayName(),
            providerName = provider.name,
            authTime = Clock.System.now(),
        )
    }

    /**
     * Read whether the UserInfo [claims] mark their `email` verified.
     *
     * Accepts the standard JSON boolean as well as the strings `"true"` and `"false"` in any
     * case, which Amazon Cognito's UserInfo endpoint returns. Any other value, such as `0`
     * or `"no"`, counts as `false`: only a recognisable yes vouches for the address.
     *
     * @param claims Raw claims from the IdP's UserInfo endpoint.
     * @return The `email_verified` flag, or `null` when the claims carry none.
     */
    fun emailVerified(claims: JsonObject): Boolean? = claims.verificationFlag("email_verified")

    /**
     * Read the GitHub account's email list.
     *
     * GitHub's user API reports only the public profile address, which is missing when the user
     * keeps every address private, and nothing about its verification. The list at
     * [GITHUB_USER_EMAILS_API_URL] holds every address of the account, each with a `verified` and
     * a `primary` flag; reading it needs the `user:email` scope.
     *
     * One request reads a hundred addresses, the most GitHub answers with at once. An account with more, of which
     * there is hardly any, is judged by these: reading on would send the token to a URL taken from the answer.
     *
     * An address listed more than once is reported once, under its first spelling: verified only
     * if every listing that says anything about it says so, and primary if any listing says so.
     * Listings are matched after lower-casing them. Ignoring case character by character instead
     * would let a lookalike such as the dotless `ı` of `fabrıkam.com`, a different domain, pass
     * for `fabrikam.com`. A listing without an address is skipped.
     *
     * @param accessToken The GitHub OAuth access token of the login.
     * @return The account's addresses in the order GitHub lists them, or `null` when the list
     *   cannot be read — no scope, an error status, a network failure, or an unexpected body,
     *   each logged.
     * @throws OutboundProxyException when the request did not get through the server's outbound
     *   proxy. Judging the public profile address instead would blame the account for it.
     */
    suspend fun fetchGitHubEmails(accessToken: String): List<GitHubEmail>? {
        val entries = try {
            val response = httpClient.get(GITHUB_USER_EMAILS_API_URL) {
                bearerAuth(accessToken)
                accept(ContentType.Application.Json)
            }
            if (!response.status.isSuccess()) {
                logger.warn {
                    "GitHub refused the account's email list (HTTP ${response.status.value}), so only " +
                        "the public profile address can be judged, and not as verified. Request the " +
                        "user:email scope."
                }
                return null
            }
            response.body<JsonArray>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutboundProxyException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Could not read the GitHub account's email list" }
            return null
        }
        return entries
            .filterIsInstance<JsonObject>()
            .mapNotNull { listing -> listing.string("email")?.let { address -> address to listing } }
            .groupBy { (address, _) -> address.lowercase() }
            .values
            .map { sameAddress ->
                val listings = sameAddress.map { (_, listing) -> listing }
                GitHubEmail(
                    email = sameAddress.first().first,
                    verified = listings.mapNotNull { it.verificationFlag("verified") }.minOrNull(),
                    primary = listings.any { (it["primary"] as? JsonPrimitive)?.booleanOrNull == true },
                )
            }
    }

    companion object {
        /**
         * GitHub's list of the authenticated account's addresses, each with a `verified` and a `primary` flag. GitHub
         * answers with 30 of them unless asked for more, and with 100 at the most.
         */
        const val GITHUB_USER_EMAILS_API_URL = "https://api.github.com/user/emails?per_page=100"

        /** The claim that identifies the user at a provider that speaks OpenID Connect. */
        private val SUBJECT_CLAIMS = listOf("sub")

        /** The claims that identify the user at GitHub, in the order they are looked for. */
        private val GITHUB_SUBJECT_CLAIMS = listOf("sub", "id", "login")
    }
}

/**
 * Extract a string value from this [JsonObject] by [key], returning `null` when the key
 * is absent, the value is JSON `null`, or the element is not a primitive.
 */
private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

/**
 * Read the verification flag under [key]: a JSON boolean, or the string `"true"` or
 * `"false"` in any case.
 *
 * A value that is present but none of these, such as `0` or `"no"`, counts as `false`: the
 * IdP said something about the address, and only a recognisable yes may vouch for it.
 *
 * @return The flag, or `null` when the key is absent or JSON `null`.
 */
private fun JsonObject.verificationFlag(key: String): Boolean? {
    val value = this[key]
    if (value == null || value is JsonNull) return null
    return (value as? JsonPrimitive)?.content?.lowercase()?.toBooleanStrictOrNull() ?: false
}
