package cz.pizavo.omnisign.data.util

/**
 * Have the JDK's default proxy selector follow the proxy settings of the operating system, by setting
 * the system property `java.net.useSystemProxies` to `true`, unless the JVM was started with a value
 * of its own, which is kept.
 *
 * The HTTP loaders of DSS ask that selector for the proxy of each request (see
 * [cz.pizavo.omnisign.data.repository.DssServiceFactory.applyProxy]). Without the property it knows
 * only the JVM's `http.proxyHost` and `https.proxyHost` properties; with it, it reads, when those are
 * not set:
 * - on Windows, the user's proxy settings through WinHTTP: a proxy script, automatic detection, or
 *   the proxy and its bypass list set by hand;
 * - on macOS, the network settings through CFNetwork, a proxy script included;
 * - on Linux, the GNOME proxy settings through GIO; other desktops are not followed.
 *
 * The selector reads the property once, when it is first loaded, so the desktop app calls this at
 * its start, before anything opens a network connection. The CLI and the server do not: their
 * operators set the JVM's proxy properties, or this one, in `JAVA_TOOL_OPTIONS`, and the CLI follows
 * the `https_proxy`, `http_proxy` and `no_proxy` environment variables where none of them is set.
 */
fun followSystemProxySettings() {
	if (System.getProperty(USE_SYSTEM_PROXIES_PROPERTY) == null) {
		System.setProperty(USE_SYSTEM_PROXIES_PROPERTY, "true")
	}
}

/** The JDK property that makes its default proxy selector read the operating system's settings. */
const val USE_SYSTEM_PROXIES_PROPERTY = "java.net.useSystemProxies"
