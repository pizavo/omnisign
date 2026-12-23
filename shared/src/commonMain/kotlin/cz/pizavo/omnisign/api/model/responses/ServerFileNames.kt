package cz.pizavo.omnisign.api.model.responses

import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.text.LEFT_OUT_OF_URL
import cz.pizavo.omnisign.domain.model.text.shownUrl

/**
 * These validation settings as the server answers a client with them: each file on the server is
 * named without the directory that holds it, and the URL a trusted list is downloaded from is shown
 * without credentials.
 *
 * The files are the custom validation policy, the file a trusted list is read from, the certificate
 * a trusted list is verified against, and the file of a directly trusted certificate. The name is
 * enough for the web app to show which file is meant, while the directory would only tell a client
 * how the server's host is laid out. A URL keeps its host and path, which tell which list is meant,
 * and has `...` where [shownUrl] leaves out its user information and its query, which only the
 * server uses.
 */
internal fun ValidationConfig.withServerFileNames(): ValidationConfig = copy(
	customPolicyPath = customPolicyPath?.fileName(),
	customTrustedLists = customTrustedLists.map { it.withServerFileNames() },
	trustedCertificates = trustedCertificates.map { it.copy(path = it.path?.fileName()) },
)

/**
 * This trusted list with the URL it is downloaded from shown without credentials, or the file it is
 * read from named without its directory, as the file of its signing certificate is.
 */
private fun CustomTrustedListConfig.withServerFileNames(): CustomTrustedListConfig = copy(
	source = if (isAddress(source)) shownUrl(source) else source.fileName(),
	signingCertPath = signingCertPath?.fileName(),
)

/**
 * Whether [text] is written as a URL, rather than as a path or a `file:` URL, which name a file on
 * the server. One the server cannot use counts too, such as one with a space before it or with a
 * single slash after its scheme, since the credentials in it are no less secret.
 */
private fun isAddress(text: String): Boolean =
	URL_SCHEME.matchAt(text, 0)?.groupValues?.get(1)?.equals("file", ignoreCase = true) == false

/**
 * The last part of this path or `file:` URL. Both separators count, whichever system the server
 * runs on.
 *
 * A URL written where a path belongs shows no credentials either. A text that is written as one
 * ([isAddress]), that holds a `?` after any [LONG_PATH_PREFIX], as hardly any path does, or that has a
 * [FRAGMENT_AFTER_HOST] is first shown as [shownUrl] shows it, so that the end of a query or a
 * fragment is not taken for the name; and a name that reads like a user and a password before a host,
 * such as `user:secret@example.org`, is not shown.
 */
private fun String.fileName(): String {
	val path = removePrefix(LONG_PATH_PREFIX)
	val shown = if (isAddress(path) || '?' in path || FRAGMENT_AFTER_HOST.matchesAt(path, 0)) shownUrl(path) else path
	val name = shown.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
	return if (':' in name.substringBeforeLast('@', missingDelimiterValue = "")) LEFT_OUT_OF_URL else name
}

/** What Windows puts before a path that is longer than its usual limit. */
private const val LONG_PATH_PREFIX = """\\?\"""

/**
 * What a URL without a scheme starts with when it has a fragment: a host with a dot in its name, a path
 * and a `#`. A `#` that ends the name of a folder, as in `conf.d/C#/policy.xml`, starts none.
 */
private val FRAGMENT_AFTER_HOST = Regex("""[^./\\:#@]+\.[^/\\#@]*/[^#]*#[^/]""")

/** The scheme a URL starts with. A single letter is a Windows drive instead. */
private val URL_SCHEME = Regex("""\s*([A-Za-z][A-Za-z0-9+.-]+):/""")
