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
 * @property credentialKey Stable lookup key for the OS keychain entry that holds
 *   the HTTP Basic password. Conventionally set to the [username] value when
 *   credentials are configured. `null` means no authentication is required.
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
    companion object {
        /** The request timeout, in milliseconds, of a timestamp server whose configuration sets none. */
        const val DEFAULT_TIMEOUT_MS = 30000

        /**
         * The message imprint hash algorithm of a timestamp server whose configuration sets none:
         * SHA-512, which DSS requests unless told otherwise and which OmniSign therefore used for
         * every timestamp before the algorithm could be chosen.
         */
        val DEFAULT_HASH_ALGORITHM: HashAlgorithm = HashAlgorithm.SHA512
    }
}
