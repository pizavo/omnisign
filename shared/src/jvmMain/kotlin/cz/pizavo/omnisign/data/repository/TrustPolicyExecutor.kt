package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.jaxb.XmlCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlCertificateRevocation
import eu.europa.esig.dss.diagnostic.jaxb.XmlChainItem
import eu.europa.esig.dss.diagnostic.jaxb.XmlSigningCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlTrusted
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.Level
import eu.europa.esig.dss.validation.reports.Reports
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.Serializable

/**
 * DSS's validation process, which can judge a document once more as if nobody trusted the authorities of what the
 * trust policy rejects: the timestamps whose authority is not trusted for timestamping, and the signatures,
 * timestamps and revocation data whose authority is none (see [vouchedForByNonAuthority]). A rejected timestamp
 * then proves nothing about the signatures and timestamps it covers, and rejected revocation data nothing about a
 * certificate.
 *
 * It takes the trust away from the certificates of these tokens alone, in the diagnostic data of the first
 * judgement, which it changes: the same certificate stays trusted where it vouches for another signer. DSS then
 * judges the tokens, and what they cover, by its own rules, and reaches the indication and sub-indication it
 * reaches for a document whose authorities it does not know. Deleting the timestamps instead would be too lenient:
 * a policy file may demand that every timestamp is valid, and DSS would no longer see the one that is not.
 *
 * A custom policy may let a timestamp pass without a trusted chain. Under such a policy the timestamps are
 * taken out of the signatures as well, together with what they prove.
 *
 * An OCSP answer whose signer may not answer for a certificate (see [refusedOcspAnswers]), or whose signer's
 * certificate was revoked (see [withAnswersOfRevokedResponders]), is taken out of the revocation data of that
 * certificate while DSS judges, so that it counts under no policy, and is put back for the report, which lists
 * it as not accepted.
 */
internal class TrustPolicyExecutor : WorkCheckingProcessExecutor() {

	/**
	 * Judge the diagnostic data of the last judgement again, without the trust in the tokens that are [rejected], and
	 * without the OCSP answers that are [refused], by the identifier of the certificate they report on. The
	 * revocation data comes first, because the copy of a certificate that a signature or timestamp gets includes the
	 * certificate's revocation data as it is then. It may be called again with other answers, and then judges the
	 * data as if the call before had not refused any.
	 *
	 * The reports of the last judgement hold the same data, so they have to be read before this changes it.
	 */
	fun judgeWithout(rejected: Set<String>, refused: Map<String, Set<String>>): Reports {
		val takenOut = takeOut(refused)
		jaxbDiagnosticData.usedRevocations.filter { it.id in rejected }.forEach { revocation ->
			val chain = distrusted(revocation.signingCertificate, revocation.certificateChain)
			revocation.signingCertificate = chain.signingCertificate
			revocation.certificateChain = chain.items
		}
		val timestamps = jaxbDiagnosticData.usedTimestamps.filter { it.id in rejected }
		timestamps.forEach { timestamp ->
			val chain = distrusted(timestamp.signingCertificate, timestamp.certificateChain)
			timestamp.signingCertificate = chain.signingCertificate
			timestamp.certificateChain = chain.items
		}
		jaxbDiagnosticData.signatures.filter { it.id in rejected }.forEach { signature ->
			val chain = distrusted(signature.signingCertificate, signature.certificateChain)
			signature.signingCertificate = chain.signingCertificate
			signature.certificateChain = chain.items
		}
		if (policy.getProspectiveCertificateChainConstraint(Context.TIMESTAMP)?.level != Level.FAIL) {
			timestamps.forEach { it.timestampedObjects.clear() }
			jaxbDiagnosticData.signatures.forEach { signature ->
				signature.foundTimestamps.removeAll { it.timestamp.id in rejected }
			}
		}
		setEnableEtsiValidationReport(false)
		return execute().also { putBack(takenOut) }
	}

	/**
	 * Take the [refused] answers out of the revocation data of the certificates they report on, also out of the
	 * copies that [putBack] gave them to, and return them by the identifier of the certificate.
	 */
	private fun takeOut(refused: Map<String, Set<String>>): Map<String, List<XmlCertificateRevocation>> {
		val taken = jaxbDiagnosticData.usedCertificates.filter { it.id in refused }.associate { certificate ->
			certificate.id to certificate.revocations.filter { it.revocation.id in refused.getValue(certificate.id) }
		}
		certificates().filter { it.id in refused }.forEach { certificate ->
			certificate.revocations.removeAll { it.revocation.id in refused.getValue(certificate.id) }
		}
		return taken
	}

	/**
	 * Put the [refused] answers back, also into the copies of the certificates that a rejected signature got
	 * meanwhile, which is where the report reads the revocation data of a signature from.
	 */
	private fun putBack(refused: Map<String, List<XmlCertificateRevocation>>) = certificates().forEach { certificate ->
		val held = certificate.revocations.map { it.revocation.id }.toSet()
		certificate.revocations.addAll(refused[certificate.id].orEmpty().filter { it.revocation.id !in held })
	}

	/** The certificates of the diagnostic data, and the copies of them that rejected signatures have. */
	private fun certificates(): List<XmlCertificate> = jaxbDiagnosticData.usedCertificates +
		jaxbDiagnosticData.signatures.mapNotNull { it.signingCertificate?.certificate }

	/**
	 * A copy of a token's certificates, the one that signed it and the ones in its [chain], in which none is
	 * trusted, each with an [XmlTrusted] that does not say it is. A copy, because DSS keeps one object for
	 * each certificate of the document, which the chain of another token may share.
	 */
	private fun distrusted(signingCertificate: XmlSigningCertificate?, chain: List<XmlChainItem>): SigningChain =
		copyOf(SigningChain(signingCertificate, ArrayList(chain))).also { copy ->
			(listOfNotNull(copy.signingCertificate?.certificate) + copy.items.mapNotNull { it.certificate })
				.flatMap { listOf(it) + it.issuers() }
				.forEach { it.trusted = XmlTrusted() }
		}

	/** The certificates of this certificate's own chain, as the diagnostic data lists them. */
	private fun XmlCertificate.issuers(): List<XmlCertificate> = certificateChain.mapNotNull { it.certificate }

	/** A copy of [chain] that shares no object with it, though its certificates still share theirs. */
	private fun copyOf(chain: SigningChain): SigningChain {
		DocumentWork.current()?.check()
		val bytes = ByteArrayOutputStream().also { out -> ObjectOutputStream(out).use { it.writeObject(chain) } }
		return ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() as SigningChain }
	}

	/**
	 * What the diagnostic data holds of a token's certificates, copied in one go.
	 *
	 * @property signingCertificate The certificate that signed the token, `null` when DSS found none.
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
