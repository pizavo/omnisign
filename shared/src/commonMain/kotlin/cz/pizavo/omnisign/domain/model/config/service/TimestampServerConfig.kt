package cz.pizavo.omnisign.domain.model.config.service

import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.value.Sensitive
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * Timestamp server (TSA) configuration.
 *
 * The HTTP Basic password is **never** stored here in a persistent form.
 * Two password sources exist:
 *
 * 1. **Persisted** — [credentialKey] is an opaque key used to look up the password
 *    from the OS-native credential store at runtime via
 *    [cz.pizavo.omnisign.domain.service.CredentialStore]. Set via
 *    `config set --timestamp-password`.
 *
 * 2. **Runtime-only** — [runtimePassword] carries a password supplied on the
 *    command line for the current invocation only. It is annotated `@Transient`
 *    so it is never written to disk, and it takes precedence over [credentialKey].
 *    Its type is [Sensitive], which unconditionally returns `***` from
 *    [toString], preventing accidental credential exposure in logs or
 *    data-class–generated string representations on all platforms.
 *
 * @property url TSA endpoint URL (RFC 3161).
 * @property username HTTP Basic auth username; stored in the config file because
 *   it is not considered secret.
 * @property credentialKey Stable lookup key, the account under [CREDENTIAL_SERVICE], of the OS
 *   keychain entry that holds the HTTP Basic password. A password stored now is keyed by the
 *   server's URL and the [username] together ([credentialKeyFor]); earlier versions keyed it by the
 *   username alone, until the desktop app or the CLI moves it at startup. A key that names another
 *   server is ignored (see [ownCredentialKey]). `null` means no authentication is required.
 * @property timeout HTTP request timeout in milliseconds.
 * @property hashAlgorithm The hash algorithm of the message imprint a request sends: the digest
 *   of the signature value or document the server timestamps, which its token carries for good.
 *   Unrelated to the signature's own hash algorithm. A server answers an algorithm it does not
 *   support with the RFC 3161 failure `badAlg`, so this is set to one the server accepts.
 * @property runtimePassword In-memory password for the current process only.
 *   Never serialized. Takes precedence over [credentialKey] when non-null.
 */
@Serializable
data class TimestampServerConfig(
    val url: String,
    val username: String? = null,
    val credentialKey: String? = null,
    val timeout: Int = DEFAULT_TIMEOUT_MS,
    val hashAlgorithm: HashAlgorithm = DEFAULT_HASH_ALGORITHM,
    @Transient val runtimePassword: Sensitive<String>? = null
) {
    /**
     * The [credentialKey] when the password stored under it may be sent to [url]: the key names the
     * server at [url] ([sameServer]), or it is of the old form that names none ([isUsernameAlone]);
     * otherwise `null`. A stored password is looked up by this key only: a configuration that was
     * imported or edited by hand can name another URL together with the key of the real server's
     * password, and that password must not go there.
     *
     * Only the server has to match. The path of the URL and the username may have changed since the
     * password was stored, as a save that changes only these keeps the key ([credentialKeyKeptFor]).
     *
     * A username and a URL can both hold an `@`, so it can be unclear where the URL starts in a key.
     * Every reading ([urlsReadFrom]) then has to name this server, so that no key made for another
     * server is ever taken for one of this server's. A key that holds a [KEY_TERMINATOR] belongs to no
     * server, as the keychain may look it up by the part before.
     */
    fun ownCredentialKey(): String? = credentialKey?.takeIf { key ->
        isUsernameAlone(key) || KEY_TERMINATOR !in key && urlsReadFrom(key).all { sameServer(it, url) }
    }

    /**
     * The [credentialKey] a configuration saved with [newUrl] and no new password keeps: this server's own
     * ([ownCredentialKey]), while [newUrl] points at the same server as [url] ([sameServer]), otherwise
     * `null`, so that a password stored for one server is never sent to another.
     */
    fun credentialKeyKeptFor(newUrl: String): String? = ownCredentialKey()?.takeIf { sameServer(newUrl, url) }

    /**
     * Whether this server receives its password in clear text, as [sendsPasswordInClear] decides
     * for its [url] and [username].
     */
    fun sendsPasswordInClear(): Boolean = sendsPasswordInClear(url, username)

    companion object {
        /**
         * Whether a timestamp server at [url] that [username] logs in to receives the password in
         * clear text: the URL is plain `http`, which carries the HTTP Basic credentials of every
         * request unencrypted, and a username is set. Every place that sets or uses a timestamp
         * server warns with this check; none refuses such a server.
         *
         * @param url The server's URL, as given, or `null` for none.
         * @param username The username, or `null` or blank for none.
         */
        fun sendsPasswordInClear(url: String?, username: String?): Boolean =
            !username.isNullOrBlank() && url?.trim()?.startsWith(PLAIN_HTTP_PREFIX, ignoreCase = true) == true

        /** The scheme and separator of a URL whose requests travel unencrypted. */
        private const val PLAIN_HTTP_PREFIX = "http://"

        /** The request timeout, in milliseconds, of a timestamp server whose configuration sets none. */
        const val DEFAULT_TIMEOUT_MS = 30000

        /**
         * The message imprint hash algorithm of a timestamp server whose configuration sets none:
         * SHA-512, which DSS requests unless told otherwise and which OmniSign therefore used for
         * every timestamp before the algorithm could be chosen.
         */
        val DEFAULT_HASH_ALGORITHM: HashAlgorithm = HashAlgorithm.SHA512

        /** The keychain service under which every timestamp server password is stored. */
        const val CREDENTIAL_SERVICE = "omnisign-tsa"

        /**
         * The [credentialKey], and keychain account, of the password that [username] uses at the
         * timestamp server at [url]: `username@url`. Keyed by both, two servers that share a username
         * keep separate passwords, so saving one never replaces the other's.
         */
        fun credentialKeyFor(url: String, username: String): String = "$username@$url"

        /**
         * Whether the credential key [key] is one of an earlier version, the username alone, and so does
         * not tell which server its password was stored for. Any key that holds the `://` of a URL names
         * a server, whatever stands before it and whatever the username is, so that a key made for one
         * server cannot pass for an old one. Neither can one that holds a [KEY_TERMINATOR].
         */
        fun isUsernameAlone(key: String): Boolean = SCHEME_SEPARATOR !in key && KEY_TERMINATOR !in key

        /**
         * Every URL that the credential key [key] can be read to name. [credentialKeyFor] puts the URL
         * right after an `@`, so each part of [key] between two of them that holds a `://` may start it,
         * the first one too, for a key written by hand without a username.
         */
        private fun urlsReadFrom(key: String): List<String> {
            val parts = key.split('@')
            return parts.indices
                .filter { SCHEME_SEPARATOR in parts[it] }
                .map { parts.drop(it).joinToString("@") }
        }

        /** What stands between the scheme and the host in the URL of every server. */
        private const val SCHEME_SEPARATOR = "://"

        /**
         * The character that ends a text for the credential store of Windows, which takes the name of an
         * entry as a C string: a key that holds one would be looked up there by the part before it, so
         * `alice`, a NUL and `@` with a URL would find the password an earlier version stored for `alice`.
         */
        private const val KEY_TERMINATOR = '\u0000'

        /**
         * Whether the URLs [first] and [second] point at the same server: they are equal, or
         * [originOf] reads the same origin from both. A URL it cannot read matches no other.
         */
        fun sameServer(first: String, second: String): Boolean =
            first == second || originOf(first)?.let { it == originOf(second) } == true

        /**
         * The origin of [url], its scheme, host and port, as `scheme://host:port` in lower case,
         * with the default port of `http` or `https` when [url] gives none. `null` when [url] is
         * not of that plain form: user information outside the characters RFC 3986 allows, so
         * that it cannot hide a second `@` or a backslash; a host other than a name of letters,
         * digits, dots and hyphens or a bracketed IPv6 address; or no port and a scheme whose
         * default is not known.
         */
        private fun originOf(url: String): String? {
            val (scheme, host, port) = ORIGIN_PATTERN.matchEntire(url)?.destructured ?: return null
            val lowerScheme = scheme.lowercase()
            val portNumber = port.toIntOrNull() ?: DEFAULT_PORTS[lowerScheme] ?: return null
            return "$lowerScheme://${host.lowercase()}:$portNumber"
        }

        /**
         * A URL's scheme, optional user information, host and optional port, followed by nothing or
         * by a path, query or fragment. [originOf] reads the scheme, host and port from its groups.
         */
        private val ORIGIN_PATTERN = Regex(
            """([A-Za-z][A-Za-z0-9+.-]*)://(?:[A-Za-z0-9._~%!$&'()*+,;=:-]*@)?""" +
                """([A-Za-z0-9.-]+|\[[0-9A-Fa-f:.]+\])(?::([0-9]{1,5}))?(?:[/?#].*)?"""
        )

        /** The port a URL of each scheme [originOf] knows connects to when it names none. */
        private val DEFAULT_PORTS = mapOf("http" to 80, "https" to 443)
    }
}
