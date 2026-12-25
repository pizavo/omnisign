package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.alert.ExceptionOnStatusAlert
import eu.europa.esig.dss.alert.StatusAlert
import eu.europa.esig.dss.alert.status.Status
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.status.SignatureStatus

/**
 * The [StatusAlert] for what DSS checks of every signature of a document before it adds a timestamp or revocation data,
 * which stops the operation unless the signatures at fault are all among the [broken] ones the document held before.
 *
 * DSS covers all signatures of a document or none, and by default one that does not verify stops it. That signature
 * gains nothing by the operation, but the others do, so it must not cost them their timestamp. Every other signature
 * still has to pass, above all the one the operation has just made: DSS throws for it as it always did.
 *
 * @param broken The DSS identifiers of the signatures that were known not to verify before the operation began.
 */
class BrokenSignatureAlert(private val broken: Set<String>) : StatusAlert {

	private val refusal = ExceptionOnStatusAlert()

	/**
	 * Throws [eu.europa.esig.dss.alert.exception.AlertException] as DSS does by default, unless [status] is about
	 * signatures that are all known to be broken.
	 */
	override fun alert(status: Status) {
		val isKnown = status is SignatureStatus &&
			status.relatedSignatures.isNotEmpty() && status.relatedSignatures.all { it.id in broken }
		if (!isKnown) refusal.alert(status)
	}
}

/**
 * Have an operation on a document go on although the [broken] signatures of the document do not verify, whatever else
 * is wrong with them: their certificates may have expired too, or be self-signed. An alert of this verifier that is
 * off, as that on expired certificates is when they are allowed, stays off.
 */
internal fun CertificateVerifier.passOver(broken: Set<String>) {
	if (broken.isEmpty()) return
	val alert = BrokenSignatureAlert(broken)
	alertOnInvalidSignature = alertOnInvalidSignature?.let { alert }
	alertOnExpiredCertificate = alertOnExpiredCertificate?.let { alert }
	alertOnNotYetValidCertificate = alertOnNotYetValidCertificate?.let { alert }
	augmentationAlertOnSelfSignedCertificateChains = augmentationAlertOnSelfSignedCertificateChains?.let { alert }
}
