package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.identifier.EntityIdentifier
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.x509.CommonCertificateSource
import java.security.PublicKey

/**
 * A certificate source without certificates that checks the current [DocumentWork] whenever DSS looks one up.
 *
 * As an adjunct source of a verifier it is among the sources DSS asks for each certificate of a document, so it
 * ends the work where a document holds many of them. It never has an answer, so it changes no result.
 *
 * DSS also compares it with each of the document's own sources, one for every signature and every OCSP answer,
 * whenever it puts them all into one list. It is equal to itself alone, as any source is.
 */
class WorkCheckingCertificateSource : CommonCertificateSource() {

	override fun getByEntityKey(entityKey: EntityIdentifier?): Set<CertificateToken> {
		DocumentWork.current()?.check()
		return emptySet()
	}

	override fun getByPublicKey(publicKey: PublicKey?): Set<CertificateToken> {
		DocumentWork.current()?.check()
		return emptySet()
	}

	override fun isKnown(token: CertificateToken?): Boolean {
		DocumentWork.current()?.check()
		return false
	}

	override fun equals(other: Any?): Boolean {
		DocumentWork.current()?.step()
		return this === other
	}

	override fun hashCode(): Int = System.identityHashCode(this)

	companion object {
		private const val serialVersionUID = 1L
	}
}
