package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.OrphanCertificateTokenWrapper
import eu.europa.esig.dss.diagnostic.OrphanRevocationTokenWrapper
import eu.europa.esig.dss.diagnostic.OrphanTokenWrapper
import eu.europa.esig.dss.diagnostic.jaxb.XmlDiagnosticData
import eu.europa.esig.dss.diagnostic.jaxb.XmlEncapsulationType
import eu.europa.esig.dss.diagnostic.jaxb.XmlOrphanRevocationToken

/**
 * DSS's [DiagnosticData] over [data], which lists the certificates and the revocation data that no signature needs
 * only once, and checks [work] whenever DSS asks for them.
 *
 * DSS asks several times for each certificate of each chain and for each timestamp. Its own class makes each list
 * anew each time, for which it compares everything in it with all that comes before, and DSS then searches the
 * list for each thing that a timestamp covers.
 */
class WorkCheckingDiagnosticData(data: XmlDiagnosticData, private val work: DocumentWork) : DiagnosticData(data) {

	private val certificates = data.orphanTokens?.orphanCertificates.orEmpty()
	private val revocations = data.orphanTokens?.orphanRevocations.orEmpty()

	private val certificateObjects by lazy { certificates(XmlEncapsulationType.BINARIES) }
	private val certificateReferences by lazy { certificates(XmlEncapsulationType.REFERENCE) }
	private val revocationObjects by lazy { revocations(XmlEncapsulationType.BINARIES) }
	private val revocationReferences by lazy { revocations(XmlEncapsulationType.REFERENCE) }

	override fun getAllOrphanCertificateObjects(): List<OrphanCertificateTokenWrapper> = checked { certificateObjects }

	override fun getAllOrphanCertificateReferences(): List<OrphanCertificateTokenWrapper> =
		checked { certificateReferences }

	override fun getAllOrphanRevocationObjects(): List<OrphanRevocationTokenWrapper> = checked { revocationObjects }

	override fun getAllOrphanRevocationReferences(): List<OrphanRevocationTokenWrapper> =
		checked { revocationReferences }

	/** What [list] returns, after a check of [work]. */
	private fun <T> checked(list: () -> List<T>): List<T> {
		work.check()
		return list()
	}

	/** The certificates that the document holds as [type] says. */
	private fun certificates(type: XmlEncapsulationType): List<OrphanCertificateTokenWrapper> =
		Listed(certificates.filter { it.encapsulationType == type }.map(::OrphanCertificateTokenWrapper))

	/** The revocation data that the document holds as [type] says. */
	private fun revocations(type: XmlEncapsulationType): List<OrphanRevocationTokenWrapper> =
		Listed(revocations.filter { it.encapsulationType == type }.map(::Revocation))

	/** What DSS says of the revocation data [token]. DSS's own class keeps its constructor for its subclasses. */
	private class Revocation(token: XmlOrphanRevocationToken) : OrphanRevocationTokenWrapper(token)

	/** The different ones of [items], which finds one of them without a look at the others and counts as a step. */
	private inner class Listed<T : OrphanTokenWrapper<*>>(items: List<T>) : AbstractList<T>() {

		private val known = LinkedHashSet(items)
		private val ordered = known.toList()

		override val size: Int get() = ordered.size

		override fun get(index: Int): T = ordered[index]

		override fun contains(element: T): Boolean {
			work.step()
			return element in known
		}
	}
}
