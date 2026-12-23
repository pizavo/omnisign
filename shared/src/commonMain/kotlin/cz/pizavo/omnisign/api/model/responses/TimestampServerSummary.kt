package cz.pizavo.omnisign.api.model.responses

import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.text.shownUrl
import kotlinx.serialization.Serializable

/**
 * Sanitized representation of [TimestampServerConfig] safe for API responses.
 *
 * The raw [TimestampServerConfig.credentialKey] (OS keychain lookup key) and any
 * in-memory password are intentionally omitted. [hasCredentials] indicates whether
 * credentials are configured so the client can reflect this in the UI without
 * exposing the actual secret material. Credentials written into the URL itself are
 * left out of [url].
 *
 * @property url TSA endpoint URL (RFC 3161) as [shownUrl] shows it: with `...` in place of its user
 *   information and its query, if it has them.
 * @property username HTTP Basic auth username; not considered secret.
 * @property hasCredentials `true` when a credential key that belongs to the server
 *   ([TimestampServerConfig.ownCredentialKey]) or a runtime password is present.
 * @property timeout HTTP request timeout in milliseconds.
 * @property hashAlgorithm The hash algorithm timestamp requests digest with; SHA-512 when a server
 *   that predates the setting leaves it out.
 */
@Serializable
data class TimestampServerSummary(
	val url: String,
	val username: String?,
	val hasCredentials: Boolean,
	val timeout: Int,
	val hashAlgorithm: HashAlgorithm = TimestampServerConfig.DEFAULT_HASH_ALGORITHM,
)

/**
 * Map a [TimestampServerConfig] to a [TimestampServerSummary] by stripping sensitive fields and the
 * credentials its URL may hold.
 */
fun TimestampServerConfig.toSummary() = TimestampServerSummary(
	url = shownUrl(url),
	username = username,
	hasCredentials = ownCredentialKey() != null || runtimePassword != null,
	timeout = timeout,
	hashAlgorithm = hashAlgorithm,
)

/**
 * Reverse-map a sanitized [TimestampServerSummary] back into a [TimestampServerConfig]
 * by leaving `credentialKey` and `runtimePassword` `null`.
 *
 * Web clients use this to fold the server-supplied summary into a domain config they
 * never sign with — the timestamp credentials live on the server side and are never
 * sent over the wire, not even in the URL, so the round-tripped value can drive read-only
 * UI but is not suitable for issuing TSA requests directly.
 */
fun TimestampServerSummary.toConfig() = TimestampServerConfig(
	url = url,
	username = username,
	credentialKey = null,
	timeout = timeout,
	hashAlgorithm = hashAlgorithm,
)
