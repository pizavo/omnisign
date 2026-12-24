package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.validation.TimestampTokenVerifier
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken
import java.util.Date

/**
 * Keeps the timestamps the trust policy rejects from counting while DSS gathers the revocation data of a
 * document; every other timestamp counts as it does without this verifier.
 *
 * DSS downloads newer revocation data for a certificate only when the document holds none from after the
 * time a timestamp it accepts proves. A document signed last year that carries last year's revocation list
 * is judged by that list alone, so a certificate revoked since would pass for a sound one once
 * [TrustPolicyExecutor] takes the timestamp away.
 *
 * @param rejected The DSS identifiers of the rejected timestamps.
 */
internal class RejectedTimestampVerifier(private val rejected: Set<String>) : TimestampTokenVerifier() {

	override fun isAcceptable(
		timestampToken: TimestampToken,
		certificateChain: List<CertificateToken>,
		controlTime: Date?,
	): Boolean = timestampToken.dssIdAsString !in rejected &&
		super.isAcceptable(timestampToken, certificateChain, controlTime)
}
