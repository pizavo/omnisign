package cz.pizavo.omnisign.data.repository

/** What a [ProxyLoginGuard] answers a request that wants to send a proxy's login. */
enum class ProxyLoginAdmission {
	/** The login may be sent, and the outcome has to be reported to the guard. */
	GRANTED,

	/** The login is withheld, because the proxy refused it less than [ProxyLoginGuard.PAUSE] ago. */
	PAUSED,

	/**
	 * The login is withheld from this request alone, because an answer that may have been the proxy's
	 * or a server's said less than [ProxyLoginGuard.PAUSE] ago that it was refused.
	 */
	DOUBTFUL,
}
