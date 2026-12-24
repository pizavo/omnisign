package cz.pizavo.omnisign.domain.model.trust

/**
 * A certificate a [TrustScope] trusts whose stored copy cannot be read, because its file is missing, is
 * damaged or cannot be opened now.
 *
 * @property fingerprint The certificate's algorithm-prefixed SHA-256 fingerprint.
 * @property subjectDN The certificate subject distinguished name as the store recorded it, or the
 *   [fingerprint] when it recorded none.
 * @property reason What is wrong with the stored copy, with its path, for an error's details and the log.
 */
data class UnreadableTrustedCertificate(
	val fingerprint: String,
	val subjectDN: String,
	val reason: String,
)
