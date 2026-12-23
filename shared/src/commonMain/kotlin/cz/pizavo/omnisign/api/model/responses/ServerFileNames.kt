package cz.pizavo.omnisign.api.model.responses

import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig

/**
 * These validation settings as the server answers a client with them: each file on the server is
 * named without the directory that holds it.
 *
 * That covers the custom validation policy, the file a trusted list is read from, the certificate
 * a trusted list is verified against, and the file of a directly trusted certificate. The name is
 * enough for the web app to show which file is meant, while the directory would only tell a client
 * how the server's host is laid out. A trusted list that is downloaded keeps its URL.
 */
internal fun ValidationConfig.withServerFileNames(): ValidationConfig = copy(
	customPolicyPath = customPolicyPath?.fileName(),
	customTrustedLists = customTrustedLists.map { it.withServerFileNames() },
	trustedCertificates = trustedCertificates.map { it.copy(path = it.path?.fileName()) },
)

/**
 * This trusted list with the file it is read from, unless it is downloaded, and its signing
 * certificate's file named without their directories.
 */
private fun CustomTrustedListConfig.withServerFileNames(): CustomTrustedListConfig = copy(
	source = if (isDownloaded(source)) source else source.fileName(),
	signingCertPath = signingCertPath?.fileName(),
)

/**
 * Whether a trusted list's [source] is a URL it is downloaded from, rather than a path or a
 * `file:` URL, which name a file on the server.
 */
private fun isDownloaded(source: String): Boolean =
	URL_SCHEME.matchAt(source, 0)?.groupValues?.get(1)?.equals("file", ignoreCase = true) == false

/**
 * The last part of this path or `file:` URL. Both separators count, whichever system the server
 * runs on.
 */
private fun String.fileName(): String = trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')

/** The scheme of a URL that names a host. A single letter is a Windows drive instead. */
private val URL_SCHEME = Regex("([A-Za-z][A-Za-z0-9+.-]+)://")
