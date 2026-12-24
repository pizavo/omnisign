package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.data.repository.OutboundProxyException
import io.ktor.server.auth.AuthenticationFailedCause

/**
 * What the answer to a login that failed at the server's outbound proxy says. Which proxy that is stands only in the
 * log.
 */
internal const val OUTBOUND_PROXY_FAILURE_MESSAGE =
    "The server could not reach the identity provider, because the proxy it goes through did not let its request " +
        "pass. Start a new sign-in, and if that fails too, tell the operator of this server."

/**
 * What kept a request to an identity provider from getting through the server's outbound proxy, as this exception or
 * a cause of it says, or `null` when it was not the proxy.
 */
internal fun Throwable.outboundProxyFailure(): String? =
    generateSequence(this) { it.cause }.firstOrNull { it is OutboundProxyException }?.message

/**
 * What kept the server from sending the code of a login through its outbound proxy, or `null` when this failure is
 * another one.
 *
 * Ktor hands over nothing of the exception but its text, which begins with the name of its class. What an identity
 * provider writes comes behind the name of another class, so it cannot pass for the proxy's failure. Should a later
 * Ktor word the text otherwise, the login counts as failed at the provider, which `OutboundProxyLoginTest` notices.
 */
internal fun AuthenticationFailedCause.Error.outboundProxyFailure(): String? {
    val beginning = "$EXCEPTION_LABEL${OutboundProxyException::class.java.name}: "
    return message.takeIf { it.startsWith(beginning) }?.removePrefix(beginning)
}

/**
 * Say for the log that a login failed because a request to its identity provider did not get through the server's
 * outbound proxy, and which settings to check.
 *
 * @param providerName The provider's configured name.
 * @param failure What went wrong at which proxy, in the words of an [OutboundProxyException], which hold no secret.
 */
internal fun outboundProxyFailureWarning(providerName: String, failure: String): String =
    "Nobody was signed in through provider '$providerName', because the server's request to it did not get through " +
        "the outbound proxy. $failure. Check the outboundProxy block of server.yml or, without one, the Java system " +
        "properties that name the proxy."
