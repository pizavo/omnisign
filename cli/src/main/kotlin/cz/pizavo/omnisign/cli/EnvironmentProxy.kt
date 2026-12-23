package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.data.repository.ProxyLogin
import cz.pizavo.omnisign.domain.model.value.Sensitive
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * The HTTP proxy a proxy environment variable, such as `https_proxy`, names in a URL such as
 * `http://user:password@proxy.example.com:3128`.
 *
 * @property variable The name of the variable, as the environment spells it.
 * @property host The proxy's host: a name, or an IP address without brackets.
 * @property port The proxy's port.
 * @property username The username of the URL, percent-decoded, or `null` when it gives none.
 * @property password The password of the URL, percent-decoded, empty when it gives none.
 */
data class EnvironmentProxy(
	val variable: String,
	val host: String,
	val port: Int,
	val username: String? = null,
	val password: Sensitive<String> = Sensitive(""),
) {

	/** The proxy as the JVM names one: an HTTP proxy at [host] and [port], its name not looked up. */
	fun toProxy(): Proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port))

	/** The login the proxy gets, or `null` when the URL gives no username. */
	fun login(): ProxyLogin? = username?.let { ProxyLogin(host, port, it, password) }

	/** The proxy as `config show` prints it: its username, address and variable, never the password. */
	fun describe(): String {
		val address = if (':' in host) "[$host]:$port" else "$host:$port"
		return listOfNotNull(username, address).joinToString("@") + " (from $variable)"
	}
}
