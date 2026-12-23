package cz.pizavo.omnisign.cli

/**
 * Where the CLI's online requests find their proxy when the configuration sets none
 * ([followProxyEnvironment]), as `config show` lists it.
 */
sealed interface ProxyFallback {

	/** The JVM is given proxy properties of its own, which name the proxy. */
	data object JvmProperties : ProxyFallback

	/**
	 * The proxy environment variables name the proxy, through [selector], which is the JVM's default
	 * proxy selector.
	 *
	 * @property selector The selector that reads the variables.
	 */
	data class Environment(val selector: EnvironmentProxySelector) : ProxyFallback

	/** Nothing names a proxy, so the requests go directly. */
	data object None : ProxyFallback
}
