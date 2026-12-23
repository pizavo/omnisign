package cz.pizavo.omnisign.web

import cz.pizavo.omnisign.web.auth.SessionOutcome
import cz.pizavo.omnisign.web.auth.WebAuthApi

/**
 * How far [WebBoot] has come, which decides what the web app renders.
 */
sealed interface WebBootState {

    /** The server is being asked what it allows, or a session with it is being established. */
    data object Connecting : WebBootState

    /**
     * The server did not say what it allows, so nobody knows whether it requires a sign-in, and
     * neither the app nor the login screen can be shown.
     */
    data object ServerUnreachable : WebBootState

    /**
     * The server has answered. The app is shown with a session, or without one on a server that
     * requires no sign-in, and the login screen otherwise.
     *
     * @property signInApi The API to sign in and out through, or `null` when the server requires no
     *   sign-in.
     * @property session Whether a session was there or could be established.
     */
    data class Connected(val signInApi: WebAuthApi?, val session: SessionOutcome) : WebBootState
}
