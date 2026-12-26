package cz.pizavo.omnisign.data.repository

/**
 * A certificate that DSS found no issuer for, although its chain does not end with it (see [holdersWithoutIssuer]).
 *
 * @property holder The name of its holder, or the identifier of the certificate when it is not at hand.
 * @property isWithoutAuthority Whether its chain holds no authority at all that a user could trust, since it is the
 *   certificate of a signer or of a timestamp server itself, and one that the operation needs an issuer for.
 */
data class IssuerlessCertificate(val holder: String, val isWithoutAuthority: Boolean = false)
