package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.jaxb.XmlCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlChainItem
import eu.europa.esig.dss.diagnostic.jaxb.XmlSigningCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlTimestamp
import eu.europa.esig.dss.diagnostic.jaxb.XmlTrusted
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.Level
import eu.europa.esig.dss.validation.executor.signature.DefaultSignatureProcessExecutor
import eu.europa.esig.dss.validation.reports.Reports
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.Serializable

/**
 * DSS's validation process, run as if nobody trusted the authorities of the timestamps the trust policy
 * rejects, so that such a timestamp proves nothing about the signatures and timestamps it covers.
 *
 * It takes the trust away from the certificates of those timestamps alone, in the diagnostic data it is
 * given and changes: the same certificate stays trusted where it vouches for a signer. DSS then judges
 * the timestamps, and what they cover, by its own rules, and reaches the indication and sub-indication it
 * reaches for a document whose timestamp authority it does not know. Deleting the timestamps instead
 * would be too lenient: a policy file may demand that every timestamp is valid, and DSS would no longer
 * see the one that is not.
 *
 * A custom policy may let a timestamp pass without a trusted chain. Under such a policy the timestamps are
 * taken out of the signatures as well, together with what they prove.
 *
 * @param rejected The DSS identifiers of the rejected timestamps.
 */
internal class TrustPolicyExecutor(private val rejected: Set<String>) : DefaultSignatureProcessExecutor() {

	override fun execute(): Reports {
		val timestamps = jaxbDiagnosticData.usedTimestamps.filter { it.id in rejected }
		timestamps.forEach(::distrust)
		if (policy.getProspectiveCertificateChainConstraint(Context.TIMESTAMP)?.level != Level.FAIL) {
			timestamps.forEach { it.timestampedObjects.clear() }
			jaxbDiagnosticData.signatures.forEach { signature ->
				signature.foundTimestamps.removeAll { it.timestamp.id in rejected }
			}
		}
		return super.execute()
	}

	/**
	 * Give [timestamp] a copy of its certificates in which none is trusted, each with an [XmlTrusted] that
	 * does not say it is. A copy, because DSS keeps one object for each certificate of the document, which a
	 * signature's chain may share.
	 */
	private fun distrust(timestamp: XmlTimestamp) {
		val chain = copyOf(SigningChain(timestamp.signingCertificate, ArrayList(timestamp.certificateChain)))
		(listOfNotNull(chain.signingCertificate?.certificate) + chain.items.mapNotNull { it.certificate })
			.flatMap { listOf(it) + it.issuers() }
			.forEach { it.trusted = XmlTrusted() }
		timestamp.signingCertificate = chain.signingCertificate
		timestamp.certificateChain.clear()
		timestamp.certificateChain.addAll(chain.items)
	}

	/** The certificates of this certificate's own chain, as the diagnostic data lists them. */
	private fun XmlCertificate.issuers(): List<XmlCertificate> = certificateChain.mapNotNull { it.certificate }

	/** A copy of [chain] that shares no object with it, though its certificates still share theirs. */
	private fun copyOf(chain: SigningChain): SigningChain {
		val bytes = ByteArrayOutputStream().also { out -> ObjectOutputStream(out).use { it.writeObject(chain) } }
		return ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() as SigningChain }
	}

	/**
	 * What the diagnostic data holds of a timestamp's certificates, copied in one go.
	 *
	 * @property signingCertificate The certificate that signed the timestamp, `null` when DSS found none.
	 * @property items The certificates from that one up to the last issuer DSS found.
	 */
	private class SigningChain(
		val signingCertificate: XmlSigningCertificate?,
		val items: ArrayList<XmlChainItem>,
	) : Serializable {
		private companion object {
			const val serialVersionUID = 1L
		}
	}
}
