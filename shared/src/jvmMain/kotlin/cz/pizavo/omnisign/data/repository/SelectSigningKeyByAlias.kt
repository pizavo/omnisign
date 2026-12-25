package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.CertificateAliases
import cz.pizavo.omnisign.data.service.fingerprintOf
import cz.pizavo.omnisign.data.service.namedBy
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.service.TokenInfo
import eu.europa.esig.dss.token.DSSPrivateKeyEntry

/**
 * Resolve, from the private keys enumerated on a single opened token, the entry the caller
 * chose by [certificateAlias], or by [fingerprint] when a listing told it.
 *
 * The collapsed sign path opens the token once and reads its keys once (a single `C_Login`,
 * hence a single secure-PIN-pad prompt on middleware that drives its own pad), then hands that
 * one enumeration here.  Each key's certificate is mapped back to its aliases via
 * [CertificateAliases] — the same function that produced the alias the caller selected — so the
 * match round-trips exactly, including the serial number that distinguishes a renewed
 * certificate from its expired predecessor on the same slot, and the fingerprint that tells apart
 * two certificates that share the rest of the alias.
 *
 * A requested alias that is **absent** from [keys] returns `null` rather than the first key, so
 * [DssSigningRepository] can retry on another slot instead of silently signing with the wrong
 * certificate, and one that names two certificates is refused.
 *
 * With a [fingerprint], the alias is not looked at. It can belong to two certificates of which the
 * listing had one, and [keys] only the other.
 *
 * @param keys Private keys enumerated from the opened token (read exactly once by the caller).
 * @param certificateAlias The alias the caller chose, or `null` to take the sole / first key.
 * @param tokenInfo Source the keys were opened from; contributes the alias's `@<id>` suffix.
 * @param fingerprint The SHA-256 fingerprint of the certificate the caller chose, or `null` to go by
 *   [certificateAlias].
 * @return The [DSSPrivateKeyEntry] whose certificate has [fingerprint], or else the one that
 *   [certificateAlias] names; the first key when both are `null`; `null` when the one requested matches
 *   no key, or [keys] is empty; or the error that the alias names more than one certificate.
 */
internal fun selectSigningKeyByAlias(
	keys: List<DSSPrivateKeyEntry>,
	certificateAlias: String?,
	tokenInfo: TokenInfo,
	fingerprint: String? = null,
): OperationResult<DSSPrivateKeyEntry?> {
	if (fingerprint != null) return keys.firstOrNull { fingerprintOf(it.certificate.certificate) == fingerprint }.right()
	if (certificateAlias == null) return keys.firstOrNull().right()
	val aliases = CertificateAliases.of(keys.map { it.certificate.certificate }, tokenInfo)
	return keys.zip(aliases).namedBy(certificateAlias) { it.second }.map { it?.first }
}
