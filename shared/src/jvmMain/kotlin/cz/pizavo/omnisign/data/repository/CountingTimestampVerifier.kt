package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.validation.TimestampTokenVerifier
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken
import java.util.Date

/**
 * Keeps the timestamps that did not count in the verdicts so far from counting while DSS gathers the revocation data
 * of a document, and has [check] note the others that DSS relies on. Those count as they do without this verifier.
 *
 * DSS downloads newer revocation data for a certificate only when the document holds none from after the
 * time a timestamp it accepts proves. A document signed last year that carries last year's revocation list
 * is judged by that list alone, so a certificate revoked since would pass for a sound one although the verdict
 * refuses the timestamp: because its authority was revoked, for example, or because the trust policy rejects it.
 *
 * @param check Knows which timestamps count (see [OcspResponderVerifier.agreesOnProofs]).
 */
internal class CountingTimestampVerifier(private val check: OcspResponderVerifier) : TimestampTokenVerifier() {

	override fun isAcceptable(
		timestampToken: TimestampToken,
		certificateChain: List<CertificateToken>,
		controlTime: Date?,
	): Boolean = check.mayProve(timestampToken) &&
		super.isAcceptable(timestampToken, certificateChain, controlTime)
			.also { accepted -> if (accepted) check.noteProof(timestampToken) }
}
