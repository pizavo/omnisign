package cz.pizavo.omnisign.web.auth

import cz.pizavo.omnisign.api.model.responses.LoginRefusal

/**
 * Result of the boot-time attempt to (re)establish a session, deciding what the app renders.
 *
 * @property authenticated `true` when a session is in hand (the app renders); `false` when the
 *   user must sign in (the login screen renders).
 * @property loginFailed `true` only when this load returned from a sign-in that did not succeed: it
 *   carried a hand-off code that could not be redeemed, or the server's refusal — so the login screen
 *   can say so, rather than presenting a bare first-time prompt. Never `true` when [authenticated] is
 *   `true`.
 * @property refusal Why the server refused that sign-in, or `null` when it named no reason this
 *   version of the app knows.
 * @property siteDataBlocked `true` only when that sign-in returned with a code that could not be redeemed because
 *   the browser does not let the app read what it stored for it.
 */
data class SessionOutcome(
    val authenticated: Boolean,
    val loginFailed: Boolean = false,
    val refusal: LoginRefusal? = null,
    val siteDataBlocked: Boolean = false,
)
