package cz.pizavo.omnisign.ui.platform

import java.net.URI
import java.net.URISyntaxException
import java.nio.file.InvalidPathException
import kotlin.io.path.Path
import kotlin.io.path.isReadable
import kotlin.io.path.isRegularFile

/** A URL scheme at the start of a source, two characters or more, so that a drive letter is none. */
private val URL_SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]+):")

/** The schemes DSS fetches a trusted list over. */
private val DSS_SCHEMES = setOf("https", "http", "file", "ftp", "ldap")

/**
 * Desktop: a URL over one of [DSS_SCHEMES] is kept once it parses as a hierarchical URI that names a
 * host, which a `file:` URI need not, as written but for its scheme, which DSS matches only in lower
 * case. A source without a scheme is read as a file path and kept as the `file:` URI of that path
 * when it is absolute.
 */
actual fun trustedListSourceUri(source: String): String? {
	val scheme = URL_SCHEME.find(source)?.groupValues?.get(1)?.lowercase() ?: return absoluteFileUri(source)
	if (scheme !in DSS_SCHEMES) return null
	val uri = try {
		URI(source)
	} catch (_: URISyntaxException) {
		return null
	}
	if (uri.isOpaque) return null
	if (scheme != "file" && uri.host == null) return null
	return scheme + source.substring(scheme.length)
}

/** The `file:` URI of [source] read as a file path, or `null` when it is no valid absolute path. */
private fun absoluteFileUri(source: String): String? {
	val path = try {
		Path(source)
	} catch (_: InvalidPathException) {
		return null
	}
	if (!path.isAbsolute) return null
	return path.toUri().toString()
}

/** Desktop: whether [path] is absolute and names a regular file the app can read. */
actual fun isReadableCertificateFile(path: String): Boolean {
	val file = try {
		Path(path)
	} catch (_: InvalidPathException) {
		return false
	}
	if (!file.isAbsolute) return false
	return file.isRegularFile() && file.isReadable()
}
