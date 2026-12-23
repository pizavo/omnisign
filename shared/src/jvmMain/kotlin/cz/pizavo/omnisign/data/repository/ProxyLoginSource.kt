package cz.pizavo.omnisign.data.repository

/**
 * A [java.net.ProxySelector] that also knows the logins of the proxies it names, as one built from
 * proxy URLs that carry a username and a password does.
 *
 * A [ProxyAuthDataLoader] with no proxy of the configuration's own goes through the proxy the JVM's
 * default selector names and, when that selector is one of these, sends the proxy its login.
 */
interface ProxyLoginSource {

	/** The logins of the proxies the selector names, each for the host and port it names them by. */
	fun proxyLogins(): List<ProxyLogin>
}
