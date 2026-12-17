package cz.pizavo.omnisign.auth

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Minimal OIDC Discovery Document as defined in
 * [OpenID Connect Discovery 1.0](https://openid.net/specs/openid-connect-discovery-1_0.html).
 *
 * Only the fields required for the authorization-code flow are captured here.
 *
 * @property issuer The IdP's canonical issuer URL. Used by [IdTokenVerifier] as the
 *   expected value of the id_token `iss` claim — OIDC requires the token's issuer to
 *   match the discovery document's issuer exactly.
 * @property authorizationEndpoint URL of the authorization endpoint.
 * @property tokenEndpoint URL of the token endpoint.
 * @property userInfoEndpoint URL of the UserInfo endpoint.
 * @property jwksUri URL of the JSON Web Key Set, fetched by [IdTokenVerifier] to resolve
 *   the public key used to sign the id_token.
 */
@Serializable
data class OidcDiscoveryDocument(
    @SerialName("issuer") val issuer: String,
    @SerialName("authorization_endpoint") val authorizationEndpoint: String,
    @SerialName("token_endpoint") val tokenEndpoint: String,
    @SerialName("userinfo_endpoint") val userInfoEndpoint: String? = null,
    @SerialName("jwks_uri") val jwksUri: String,
)
