package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.alert.StatusAlert
import eu.europa.esig.dss.alert.status.Status
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.status.SignatureStatus

/**
 * The [StatusAlert] for expired signing certificates that lets an operation go on and keeps which signatures DSS found
 * unproven: their certificate has expired, and no timestamp DSS accepts shows that they were made before.
 *
 * DSS accepts a timestamp only with revocation data for the certificate of its server that counts, so what the
 * timestamp states does not tell, nor does what the document holds alone: DSS asks for the data that is missing. As it
 * extends every signature of a document or none, it refuses the whole document for one such signature.
 */
internal class UnprovenSignatureCollector : StatusAlert {

	private val collected = mutableSetOf<String>()

	/** The DSS identifiers of the signatures found unproven so far. */
	val signatures: Set<String> get() = collected

	/** Keep the signatures that [status], what DSS says of expired signing certificates, is about. */
	override fun alert(status: Status) {
		if (status is SignatureStatus) status.relatedSignatures.mapTo(collected) { it.id }
	}
}

/**
 * Have an operation with this verifier go on in spite of the signatures DSS finds unproven, and collect them. Where
 * expired certificates are allowed, DSS does not ask for a proof, and nothing is collected.
 */
internal fun CertificateVerifier.collectUnproven(): UnprovenSignatureCollector =
	UnprovenSignatureCollector().also { collector ->
		alertOnExpiredCertificate = alertOnExpiredCertificate?.let { collector }
	}
