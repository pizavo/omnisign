package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.config.oidcClientSecretEnvVar
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.OAuth2Exception
import io.ktor.server.auth.OAuth2InvalidGrantError

/** The error codes with which a token endpoint refuses the code itself: RFC 6749's, and GitHub's. */
private val CODE_ERRORS = setOf("invalid_grant", "bad_verification_code")

/** The error codes with which a token endpoint refuses the client or its secret: RFC 6749's two, and GitHub's. */
private val CLIENT_ERRORS = setOf("invalid_client", "unauthorized_client", "incorrect_client_credentials")

/** The error code with which a token endpoint refuses the redirect URI, for the providers that tell it apart. */
private const val REDIRECT_URI_ERROR = "redirect_uri_mismatch"

/** What stands before the error code at the end of the text of an [OAuth2Exception.UnknownException]. */
private const val ERROR_CODE_LABEL = "(error code = "

/**
 * An error code that may stand in the log. The provider writes the code, so one that is longer or holds anything else,
 * such as a line break, is not repeated there.
 */
private val LOGGABLE_ERROR_CODE = Regex("[A-Za-z0-9_.-]{1,64}")

/**
 * Say for the log that the identity provider did not redeem the code of a login, with the error code it gave and the
 * settings to check.
 *
 * Nothing else of the provider's answer is repeated: Ktor's text of [failure] can hold all of it.
 *
 * @param providerName The provider's configured name.
 * @param failure What Ktor reports of the exchange, once the code has been sent to the provider's token endpoint.
 */
internal fun failedCodeExchangeWarning(providerName: String, failure: AuthenticationFailedCause.Error): String {
    val sent = errorCodeOf(failure)
    val code = sent?.takeIf { LOGGABLE_ERROR_CODE.matches(it) }
    val outcome = when {
        code != null -> "refused the authorization code of a login ($code)"
        sent != null -> "refused the authorization code of a login with an error code of a form that is not logged"
        else -> "did not redeem the authorization code of a login and named no error code"
    }
    val advice = when (code) {
        in CODE_ERRORS ->
            "If this happens to every login, check that the redirect URI registered at the provider is the one this " +
                "server logged at startup, and that the clocks of both are right."

        in CLIENT_ERRORS ->
            "Check the provider's clientId in the server's configuration and its client secret, " +
                "${oidcClientSecretEnvVar(providerName)}."

        REDIRECT_URI_ERROR ->
            "Check that the redirect URI registered at the provider is the one this server logged at startup, and " +
                "that OMNISIGN_EXTERNAL_URL is the server's public address."

        else ->
            "If this happens to every login, check the provider's clientId, its client secret and the redirect URI " +
                "registered there, and that this server reaches the provider's token endpoint."
    }
    return "Provider '$providerName' $outcome, so nobody was signed in. $advice"
}

/**
 * The error code the token endpoint gave for [failure], as it wrote it, or `null` when it gave none.
 *
 * Ktor has a type of its own for `invalid_grant` alone. Any other code it hands over only at the end of the text of an
 * [OAuth2Exception.UnknownException], after the provider's description. Should a later Ktor word that text otherwise,
 * the warning names no code, which `RefusedLoginTest` notices.
 */
private fun errorCodeOf(failure: AuthenticationFailedCause.Error): String? = when {
    failure is OAuth2InvalidGrantError -> "invalid_grant"
    "${OAuth2Exception.UnknownException::class.java.name}: " !in failure.message -> null
    ERROR_CODE_LABEL !in failure.message -> null
    else -> failure.message.substringAfterLast(ERROR_CODE_LABEL).removeSuffix(")")
}
