package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.alert.ExceptionOnStatusAlert
import eu.europa.esig.dss.alert.StatusAlert
import eu.europa.esig.dss.alert.status.Status
import eu.europa.esig.dss.spi.validation.status.SignatureStatus

/**
 * The [StatusAlert] for DSS's check of the signatures of a document it is about to extend, which stops the
 * extension only for a signature that an embedded evidence record preserves.
 *
 * DSS sends two complaints to this one alert
 * ([eu.europa.esig.dss.spi.validation.CertificateVerifier.setAugmentationAlertOnHigherSignatureLevel]), and
 * throws for both unless told otherwise. One is that a signature already has a higher level than the step adds.
 * An extension covers every signature of a document, so that complaint is no reason to stop while another
 * signature lacks what the step adds, as when a second person signs a contract the first one archived: the one
 * that has it only gains another timestamp or newer revocation data. [DssArchivingRepository] refuses the case in
 * which every signature is above the level asked for itself, before it reaches DSS. The other complaint is that an
 * evidence record preserves a signature. The record covers the signature as it stands, so anything added to the
 * signature could break it, and the extension still stops with DSS's exception.
 */
class EmbeddedEvidenceRecordAlert : StatusAlert {

	private val refusal = ExceptionOnStatusAlert()

	/**
	 * Throws [eu.europa.esig.dss.alert.exception.AlertException] as DSS does by default, unless [status] is about
	 * signatures of which none has an embedded evidence record.
	 */
	override fun alert(status: Status) {
		val preserved = status !is SignatureStatus ||
			status.relatedSignatures.any { it.embeddedEvidenceRecords.orEmpty().isNotEmpty() }
		if (preserved) refusal.alert(status)
	}
}
