package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.data.repository.ProxyLogin
import cz.pizavo.omnisign.data.repository.ProxyLoginSource
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * The CLI's proxy selector where the JVM is given no proxy of its own: it names the proxies the
 * `https_proxy`, `http_proxy` and `no_proxy` environment variables set ([EnvironmentProxySettings]),
 * and knows the logins their URLs carry.
 *
 * It reads the variables when it is first asked, so that the warnings about a variable it cannot
 * use come when the CLI first goes online, or when `config show` lists the proxy, and not before
 * every command.
 *
 * @param environment The environment variables, by their names as the environment spells them.
 * @param warn Reports a variable, or an entry of one, that is left out, and why.
 */
class EnvironmentProxySelector(environment: Map<String, String>, warn: (String) -> Unit) :
	ProxySelector(), ProxyLoginSource {

	/** The proxies the environment names, read on first use. */
	val settings: EnvironmentProxySettings by lazy { readEnvironmentProxySettings(environment, warn) }

	/** The proxy [settings] names for [uri], or [Proxy.NO_PROXY] when the request goes directly. */
	override fun select(uri: URI): List<Proxy> = listOf(settings.proxyFor(uri)?.toProxy() ?: Proxy.NO_PROXY)

	/** Nothing: a proxy that cannot be reached fails the request. */
	override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit

	override fun proxyLogins(): List<ProxyLogin> = settings.logins()
}
