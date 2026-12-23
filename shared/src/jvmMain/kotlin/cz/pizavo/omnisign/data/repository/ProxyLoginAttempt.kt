package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.auth.Credentials
import org.apache.hc.core5.http.HttpResponse
import org.apache.hc.core5.http.HttpStatus
import org.apache.hc.core5.http.protocol.HttpContext

/**
 * One request's use of its proxy's [login], from the proxy's challenge to its verdict, which it
 * reports to [guard]. It covers every time HttpClient sends the request to one server, so also when it
 * sends it again after a broken connection. [ProxyLoginExec] puts it into the request's context, where
 * [ProxyCredentialsProvider] takes the credentials from it, [ProxySchemesExec] the schemes, and
 * [ProxyLoginRequestExecutor] the permission to send each message that carries the login.
 *
 * The [guard] is asked before the login is used for the first time, and again before it is used after
 * the proxy has taken it, as HttpClient keeps a login and sends it along with whatever follows. In
 * between, it is asked before every message that carries the login whether that may still leave. A
 * login that was refused, or that the guard withholds, is not used again in the same attempt.
 *
 * @property login The login of the proxy on the request's route.
 * @property guard The guard every loader of the program shares.
 * @property mayBeRelayed Whether a `407` to the request may come from a server a document names. It
 *   then only makes the login doubtful ([ProxyLoginGuard.doubted]).
 * @param isForProxyItself Whether the request is for the proxy's own address, such as a page about its
 *   state. It gets no login: HttpClient keeps one state for the proxy and the server there, so that it
 *   would send the login to the server as well, and again for each refusal without an end.
 * @param answeredIn The scheme the proxy was answered in before this attempt, where a redirect began it,
 *   or `null`.
 * @property isAborted Whether the request has been cancelled.
 */
class ProxyLoginAttempt(
	val login: ProxyLogin,
	private val guard: ProxyLoginGuard,
	private val mayBeRelayed: Boolean = false,
	isForProxyItself: Boolean = false,
	answeredIn: String? = null,
	private val isAborted: () -> Boolean = { false },
) {
	/**
	 * How far the use of the login has come. In [GRANTED], and in [CONTINUED] after a `407` that goes on
	 * with the login instead of refusing it, it may be sent and the guard waits for the outcome. In
	 * [BARRED] the request never gets it.
	 */
	private enum class State { BARRED, UNUSED, PAUSED, DOUBTFUL, GRANTED, CONTINUED, REFUSED, TAKEN }

	private var state = if (isForProxyItself) State.BARRED else State.UNUSED

	/** The scheme the proxy was last answered in, with the login or a Kerberos ticket, or `null` before that. */
	var answeredIn: String? = answeredIn
		private set

	/**
	 * The schemes the proxy's challenge is answered in: all it may be answered in ([proxyAuthSchemes])
	 * until it has been answered, and then only the one it was answered in. A server that answers `407`
	 * through the proxy could otherwise ask for the password in `Basic`, which shows it.
	 */
	fun schemes(): List<String> = answeredIn?.let(::listOf) ?: proxyAuthSchemes(login)

	/**
	 * The credentials that answer the proxy's challenge in the scheme named [scheme], or `null` when
	 * the login is not sent in it ([ProxyLogin.isSentIn]), was refused, or is withheld by [guard].
	 */
	fun credentialsFor(scheme: String?): Credentials? {
		if (!login.isSentIn(scheme) || !mayUseLogin()) return null
		state = State.GRANTED
		return login.credentialsFor(scheme)
	}

	/**
	 * Whether a message may leave that carries the login in [scheme]. If so, tell its answer to [answered].
	 *
	 * None may in a scheme the proxy is not answered in ([schemes]). HttpClient keeps the `Basic` a tunnel was opened
	 * with, and after a redirect it would send that over `http` without being asked, where the proxy may pass it on.
	 */
	fun send(scheme: String): Boolean {
		if (schemes().none { it.equals(scheme, ignoreCase = true) } || !mayUseLogin()) return false
		answerIn(scheme)
		return true
	}

	/** Note that a message answers the proxy in [scheme], from when on it is answered in no other ([schemes]). */
	fun answerIn(scheme: String) {
		answeredIn = scheme
	}

	/**
	 * Note the [response] to a message that carried the login. Any but a `407` shows that the proxy took
	 * the login, whatever the server behind it answers. A `407` refuses it, unless it goes on with the
	 * login ([continuesProxyLogin]), which it may do once.
	 */
	fun answered(response: HttpResponse) {
		if (response.code != HttpStatus.SC_PROXY_AUTHENTICATION_REQUIRED) {
			state = State.TAKEN
			guard.accepted(login)
		} else if (state == State.GRANTED && response.continuesProxyLogin(answeredIn.orEmpty())) {
			state = State.CONTINUED
		} else {
			state = State.REFUSED
			if (mayBeRelayed) guard.doubted(login) else guard.refused(login)
		}
	}

	/**
	 * Why a `407` ended the request, when it is a verdict on the login: the login was sent and refused,
	 * or withheld because it had been. It is `null` when the proxy did not ask for it in a scheme it is
	 * sent in, or had taken it, so that the server sent the `407`.
	 */
	fun refusal(): ProxyLoginRefusedException? = when (state) {
		State.PAUSED -> ProxyLoginRefusedException(login)
		State.DOUBTFUL -> ProxyLoginRefusedException(login, mayBeRelayed = true)
		State.REFUSED -> ProxyLoginRefusedException(login, mayBeRelayed)
		State.BARRED, State.UNUSED, State.GRANTED, State.CONTINUED, State.TAKEN -> null
	}

	/** End the attempt. One still without a verdict, as after a broken connection, is reported as undecided. */
	fun close() {
		if (isOnTrial()) guard.undecided(login)
	}

	/**
	 * Whether the login may be used now: whether [guard] lets the request through with it or, while the
	 * guard waits for the outcome, whether it still does.
	 */
	private fun mayUseLogin(): Boolean {
		val admission = when (state) {
			State.UNUSED, State.TAKEN -> guard.admit(login, mayBeRelayed, isAborted)
			State.GRANTED, State.CONTINUED -> guard.stillAdmits(login, mayBeRelayed)
			State.BARRED, State.PAUSED, State.DOUBTFUL, State.REFUSED -> return false
		}
		if (admission != ProxyLoginAdmission.GRANTED) close()
		state = when (admission) {
			ProxyLoginAdmission.GRANTED -> if (isOnTrial()) state else State.GRANTED
			ProxyLoginAdmission.PAUSED -> State.PAUSED
			ProxyLoginAdmission.DOUBTFUL -> State.DOUBTFUL
		}
		return isOnTrial()
	}

	/** Whether the guard has let the request through with the login and waits for the outcome. */
	private fun isOnTrial(): Boolean = state == State.GRANTED || state == State.CONTINUED

	companion object {
		/** The name of the context attribute that holds the attempt. */
		const val ATTRIBUTE = "omnisign.proxy-login"

		/** The attempt of the request [context] belongs to, or `null` when its proxy has no login. */
		fun of(context: HttpContext?): ProxyLoginAttempt? = context?.getAttribute(ATTRIBUTE) as? ProxyLoginAttempt
	}
}
