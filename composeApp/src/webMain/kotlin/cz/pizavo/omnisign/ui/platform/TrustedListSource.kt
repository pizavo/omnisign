package cz.pizavo.omnisign.ui.platform

/**
 * Web: the browser reaches no local file, so only an `https:` or `http:` URL could be stored. The web
 * app shows no form that adds a trusted list, so this only completes the declaration.
 */
actual fun trustedListSourceUri(source: String): String? =
		source.takeIf { it.startsWith("https://") || it.startsWith("http://") }

/** Web: the browser reads no file by its path, so no signing certificate path is readable. */
actual fun isReadableCertificateFile(path: String): Boolean = false
