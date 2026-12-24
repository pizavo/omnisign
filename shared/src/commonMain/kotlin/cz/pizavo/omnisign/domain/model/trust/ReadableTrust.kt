package cz.pizavo.omnisign.domain.model.trust

/**
 * What could be read of the certificates a [TrustScope] trusts, and which of them could not be.
 *
 * Returned by [cz.pizavo.omnisign.domain.repository.TrustStore.resolveReadable]. A caller that goes on
 * with [anchors] alone has to say so when [unreadable] is not empty.
 *
 * @property anchors The certificates that could be read, each at full trust.
 * @property unreadable The certificates that could not be read and are thus not among [anchors].
 */
class ReadableTrust(
	val anchors: List<ResolvedTrustAnchor>,
	val unreadable: List<UnreadableTrustedCertificate> = emptyList(),
)
