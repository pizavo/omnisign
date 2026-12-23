package cz.pizavo.omnisign.web

import cz.pizavo.omnisign.api.model.responses.CapabilitiesResponse
import cz.pizavo.omnisign.domain.repository.CapabilitiesRepository
import cz.pizavo.omnisign.web.auth.SessionOutcome
import cz.pizavo.omnisign.web.auth.WebAuthApi
import cz.pizavo.omnisign.web.auth.WebSessionState
import cz.pizavo.omnisign.web.auth.establishSession
import cz.pizavo.omnisign.web.auth.signInApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Connects the web app to its server as the page loads: asks the server for its capabilities, and establishes a
 * session when they say that it requires a sign-in.
 *
 * Until the server has answered, nobody knows whether it requires a sign-in, so [state] then allows neither the app
 * nor the login screen. A server that restarts, or a proxy that answers in its place meanwhile, is often back within
 * seconds, so the capabilities are asked for [attempts] times before the server counts as unreachable; after that, the
 * user asks again through [connect].
 *
 * A hand-off code with which the identity provider's answer has returned to this page stays in the address bar, and
 * its verifier in the tab's storage, until the server has answered, because only [establishSession] takes them. A
 * retry, or a reload, therefore still completes the sign-in while the server takes the code.
 *
 * @param capabilities Reads the server's capabilities.
 * @param authApi The API to sign in through, used only when the server requires a sign-in.
 * @param sessionState Set to whether there is a session once the server has answered.
 * @param attempts How many times one [connect] asks for the capabilities.
 * @param pause How long to wait before asking again.
 * @param attemptTimeout How long to wait for each answer, so that a server that takes the connection and never
 *   answers counts as unreachable too.
 */
class WebBoot(
    private val capabilities: CapabilitiesRepository,
    private val authApi: WebAuthApi,
    private val sessionState: WebSessionState,
    private val attempts: Int = 3,
    private val pause: Duration = 1.seconds,
    private val attemptTimeout: Duration = 10.seconds,
) {

    /** Held while a [connect] is under way. */
    private val connecting = Mutex()

    private val _state = MutableStateFlow<WebBootState>(WebBootState.Connecting)

    /** How far the boot has come. */
    val state: StateFlow<WebBootState> = _state.asStateFlow()

    /**
     * Ask the server for its capabilities and establish a session with it when it requires one, leaving the outcome
     * in [state], which is [WebBootState.Connecting] meanwhile.
     *
     * It does nothing while another call is under way, so that a second click on the retry button does not spend the
     * refresh token twice.
     */
    suspend fun connect() {
        if (!connecting.tryLock()) return
        try {
            _state.value = WebBootState.Connecting
            val server = readCapabilities()
            _state.value = if (server == null) WebBootState.ServerUnreachable else enter(server)
        } finally {
            connecting.unlock()
        }
    }

    /**
     * Ask for the capabilities until the server answers with them, [attempts] times at most.
     *
     * @return The capabilities, or `null` when the server answered with them none of the times.
     */
    private suspend fun readCapabilities(): CapabilitiesResponse? {
        repeat(attempts) { attempt ->
            if (attempt > 0) delay(pause)
            withTimeoutOrNull(attemptTimeout) { capabilities.get().getOrNull() }?.let { return it }
        }
        return null
    }

    /**
     * Establish a session with a server that has answered with the capabilities [server], when it requires one.
     */
    private suspend fun enter(server: CapabilitiesResponse): WebBootState.Connected {
        val api = signInApi(server) { authApi }
        val session = if (api != null) establishSession(api) else SessionOutcome(authenticated = true)
        sessionState.set(session.authenticated)
        return WebBootState.Connected(api, session)
    }
}
