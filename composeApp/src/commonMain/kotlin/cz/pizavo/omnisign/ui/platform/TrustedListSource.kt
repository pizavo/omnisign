package cz.pizavo.omnisign.ui.platform

/**
 * The source to store for a custom trusted list typed as [source]: a URL DSS can fetch, kept as
 * written but for its scheme, which is stored in lower case as DSS matches it, or the `file:` URI of
 * an absolute file path, as the CLI's `config tl add` stores one. `null` when [source] is neither,
 * such as a relative path, a URL over a scheme DSS does not fetch, or a `file:` URL whose path holds
 * backslashes, since DSS could load none of them.
 */
expect fun trustedListSourceUri(source: String): String?

/**
 * Whether [path] is the absolute path of a file this platform can read, as the signing certificate
 * of a custom trusted list has to be.
 */
expect fun isReadableCertificateFile(path: String): Boolean
