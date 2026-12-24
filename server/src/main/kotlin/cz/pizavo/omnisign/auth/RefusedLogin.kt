package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import io.ktor.http.URLBuilder
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondRedirect
import io.ktor.util.AttributeKey

/** Call attribute holding the `state` of the login [acceptLoginState] has accepted. */
private val ACCEPTED_LOGIN_STATE = AttributeKey<String>("OmniSignAcceptedLoginState")

/** Call attribute holding what [takeLoginRequest] has taken out of the store for this call. */
private val TAKEN_LOGIN_REQUEST = AttributeKey<LoginRequest>("OmniSignTakenLoginRequest")

/**
 * Note that the login with [state] is one this server issued and this browser started: the nonce manager has accepted
 * the `state`, and the browser held the login cookie set for it (see [setLoginFlowCookie]).
 *
 * Without both, nobody knows whose login a callback belongs to, so only a login noted here is ever returned to the
 * page it was started from (see [takeLoginRequest]).
 *
 * @param state The callback's `state`, once both checks have passed.
 */
fun ApplicationCall.acceptLoginState(state: String) {
    attributes.put(ACCEPTED_LOGIN_STATE, state)
}

/**
 * Whether [acceptLoginState] has accepted the login of this callback. If not, the login is over, or it is not known to
 * be one that this server started in this browser.
 */
fun ApplicationCall.hasAcceptedLoginState(): Boolean = ACCEPTED_LOGIN_STATE in attributes

/**
 * Take what the browser app that started this callback's login asked for out of [store], so that no later callback can
 * use it. Within the call it stays at hand: asked again, this gives the same request.
 *
 * @return The request, or `null` when [acceptLoginState] has accepted no login for this call, or the login was started
 *   without a hand-off.
 */
suspend fun ApplicationCall.takeLoginRequest(store: LoginRequestStore): LoginRequest? {
    val state = attributes.getOrNull(ACCEPTED_LOGIN_STATE) ?: return null
    return attributes.getOrNull(TAKEN_LOGIN_REQUEST)
        ?: store.consume(state)?.also { attributes.put(TAKEN_LOGIN_REQUEST, it) }
}

/**
 * Send the browser of a refused login back to the page it was started from, naming [refusal] in the query parameter
 * [LoginRefusal.PARAMETER], so that the app can say why the user is not signed in.
 *
 * Like a hand-off, it goes only to a page `auth.allowedRedirectUris` lists.
 *
 * @param request What the app asked for when it started the login, from [takeLoginRequest].
 * @param refusal Why the login was refused.
 * @param allowedRedirectUris The server's `auth.allowedRedirectUris`.
 * @return `false`, with the call left unanswered, when the login was started without a hand-off or names a page the
 *   list lacks.
 */
suspend fun ApplicationCall.returnRefusedLogin(
    request: LoginRequest?,
    refusal: LoginRefusal,
    allowedRedirectUris: List<String>,
): Boolean {
    val returnTo = request?.returnTo?.takeIf { isRedirectUriAllowed(it, allowedRedirectUris) } ?: return false
    respondRedirect(
        URLBuilder(returnTo).apply { parameters.append(LoginRefusal.PARAMETER, refusal.name) }.buildString(),
    )
    return true
}
