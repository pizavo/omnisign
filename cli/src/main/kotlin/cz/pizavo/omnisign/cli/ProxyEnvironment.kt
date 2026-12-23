package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.data.util.USE_SYSTEM_PROXIES_PROPERTY
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.ProxySelector
import java.net.URI
import java.net.URISyntaxException

/** Logger of the proxy environment variables the CLI cannot use. */
private val logger = KotlinLogging.logger {}

/** The variables that name the proxy of `http://` URLs, in the order they are read. */
private val HTTP_PROXY_VARIABLES = listOf("http_proxy", "HTTP_PROXY")

/** The variables that name the proxy of `https://` URLs, in the order they are read. */
private val HTTPS_PROXY_VARIABLES = listOf("https_proxy", "HTTPS_PROXY")

/** The variables that list the hosts reached without the proxy, in the order they are read. */
private val NO_PROXY_VARIABLES = listOf("no_proxy", "NO_PROXY")

/** The variable a web server sets for a CGI script, which gets each header of a request in a variable too. */
private const val CGI_VARIABLE = "REQUEST_METHOD"

/** The variable that, in a CGI script, holds the `Proxy` header of the request, whoever sent it. */
private const val CGI_PROXY_HEADER = "HTTP_PROXY"

/** The JVM's properties that name a proxy; the JVM is given a proxy of its own when one is set. */
private val JVM_PROXY_PROPERTIES = listOf("http.proxyHost", "https.proxyHost", "socksProxyHost")

/** The only scheme of a proxy URL the CLI can use. */
private const val HTTP_SCHEME = "http"

/** What separates the scheme of a URL from the rest. */
private const val SCHEME_SEPARATOR = "://"

/** The port of a proxy whose URL names none, the default port of its scheme. */
private const val DEFAULT_PROXY_PORT = 80

/** A run of escapes of two hexadecimal digits each, which together encode UTF-8 bytes. */
private val ESCAPES = Regex("(%[0-9A-Fa-f]{2})+")

/**
 * Have the CLI's online requests follow the proxy environment variables, as curl, git and pip do,
 * where the JVM is given no proxy of its own: install an [EnvironmentProxySelector] as the JVM's
 * default proxy selector when [environment] sets `https_proxy`, `http_proxy` or their upper-case
 * spellings.
 *
 * The proxy `config set` gives the CLI comes first, as every loader goes through it whatever the
 * selector names (see [cz.pizavo.omnisign.data.repository.DssServiceFactory.applyProxy]). Next come
 * the JVM's proxy properties: when one of [JVM_PROXY_PROPERTIES] is set, or
 * `java.net.useSystemProxies` is `true`, the variables are left alone, so that the JVM's own
 * selector names the proxy.
 *
 * @param environment The environment variables, by their names as the environment spells them.
 * @param property Reads a system property of the JVM.
 * @param install Makes a selector the JVM's default proxy selector.
 * @param warn Reports a variable, or an entry of one, that is left out, and why.
 * @return Where the requests find their proxy when the configuration sets none.
 */
fun followProxyEnvironment(
	environment: Map<String, String> = System.getenv(),
	property: (String) -> String? = System::getProperty,
	install: (ProxySelector) -> Unit = ProxySelector::setDefault,
	warn: (String) -> Unit = { message -> logger.warn { message } },
): ProxyFallback {
	val jvmProxy = JVM_PROXY_PROPERTIES.any { !property(it).isNullOrBlank() }
	if (jvmProxy || property(USE_SYSTEM_PROXIES_PROPERTY).toBoolean()) return ProxyFallback.JvmProperties
	if ((HTTP_PROXY_VARIABLES + HTTPS_PROXY_VARIABLES).all { environment[it].isNullOrBlank() }) {
		return ProxyFallback.None
	}
	val selector = EnvironmentProxySelector(environment, warn)
	install(selector)
	return ProxyFallback.Environment(selector)
}

/**
 * The proxies [environment] names and the hosts reached without them.
 *
 * Each proxy is read from the first of its variables, the lower-case one before the other, that names
 * a proxy the CLI can use: a URL `http://host:port`, `http://` and the port 80 when it names none, with
 * a username and a password, percent-encoded, or without. A variable that names any other, such as a
 * `socks5://` or an `https://` proxy, or that is no such URL, is left out with a warning through [warn],
 * which never shows its value, as that may hold a password. So is `HTTP_PROXY` in a CGI script, where
 * it is a header of the request, so that whoever sends the request could name the proxy.
 *
 * The hosts are the comma-separated entries of the first of [NO_PROXY_VARIABLES] that is set, each
 * read by [NoProxyRule.parse]; an entry that writes no rule is left out with a warning.
 *
 * @param environment The environment variables, by their names as the environment spells them.
 * @param warn Reports a variable, or an entry of one, that is left out, and why.
 */
fun readEnvironmentProxySettings(environment: Map<String, String>, warn: (String) -> Unit): EnvironmentProxySettings {
	val bypassVariable = NO_PROXY_VARIABLES.firstOrNull { !environment[it].isNullOrBlank() }
	val entries = bypassVariable?.let { environment[it] }.orEmpty().split(',').map { it.trim() }
	return EnvironmentProxySettings(
		http = firstProxy(HTTP_PROXY_VARIABLES, environment, warn),
		https = firstProxy(HTTPS_PROXY_VARIABLES, environment, warn),
		bypass = entries.filter { it.isNotEmpty() }.mapNotNull { entry ->
			val rule = NoProxyRule.parse(entry)
			if (rule == null) {
				warn(
					"The entry '$entry' of $bypassVariable is left out: it is not a host name, a domain, " +
						"an IP address or a range such as 10.0.0.0/8, nor one of the first three with a port."
				)
			}
			rule?.let { entry to it }
		},
		bypassVariable = bypassVariable,
	)
}

/** The proxy of the first of [variables] that names one the CLI can use, or `null` when none does. */
private fun firstProxy(
	variables: List<String>,
	environment: Map<String, String>,
	warn: (String) -> Unit,
): EnvironmentProxy? = variables.firstNotNullOfOrNull { variable ->
	val value = environment[variable]?.trim().orEmpty()
	when {
		value.isEmpty() -> null
		variable == CGI_PROXY_HEADER && CGI_VARIABLE in environment -> {
			warn("The proxy in $variable is left out: in a CGI script, whoever sends the request can set it.")
			null
		}
		else -> environmentProxy(variable, value, warn)
	}
}

/**
 * The proxy the URL [value] of [variable] names, or `null`, with a warning through [warn], when it
 * names none the CLI can use.
 */
private fun environmentProxy(variable: String, value: String, warn: (String) -> Unit): EnvironmentProxy? {
	val uri = try {
		URI(if (SCHEME_SEPARATOR in value) value else "$HTTP_SCHEME$SCHEME_SEPARATOR$value")
	} catch (_: URISyntaxException) {
		null
	}
	val scheme = uri?.scheme?.lowercase() ?: HTTP_SCHEME
	if (scheme != HTTP_SCHEME) {
		warn("The proxy in $variable is left out: it is a $scheme:// proxy, and only an http:// one can be used.")
		return null
	}
	val authority = uri?.takeUnless(::cutsCredentialsShort)?.let(UrlAuthority::of)
	if (authority == null) {
		warn(
			"The proxy in $variable is left out: it is not a URL such as http://proxy.example.com:3128, or its " +
				"username or password has a character that must be percent-encoded, as # is as %23."
		)
		return null
	}
	val userInfo = authority.userInfo.orEmpty()
	return EnvironmentProxy(
		variable = variable,
		host = authority.host,
		port = authority.port ?: DEFAULT_PROXY_PORT,
		username = percentDecoded(userInfo.substringBefore(':')).takeIf { it.isNotEmpty() },
		password = Sensitive(percentDecoded(userInfo.substringAfter(':', missingDelimiterValue = ""))),
	)
}

/**
 * Whether [uri] has an `@` after its host, as when a `/`, `?` or `#` in the password, which had to be
 * percent-encoded, ends the host early: read as it stands, part of the password would be the port.
 */
private fun cutsCredentialsShort(uri: URI): Boolean =
	listOfNotNull(uri.rawPath, uri.rawQuery, uri.rawFragment).any { '@' in it }

/** [text] with each run of `%` escapes replaced by the UTF-8 characters its bytes encode. */
private fun percentDecoded(text: String): String = ESCAPES.replace(text) { escapes ->
	escapes.value.chunked(3).map { it.drop(1).toInt(16).toByte() }.toByteArray().decodeToString()
}
