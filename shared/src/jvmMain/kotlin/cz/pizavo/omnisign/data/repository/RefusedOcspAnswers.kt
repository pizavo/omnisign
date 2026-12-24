package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.CertificateRevocationWrapper
import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.TokenProxy
import eu.europa.esig.dss.enumerations.RevocationType
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.x509.ListCertificateSource

/**
 * The OCSP answers that count for nothing because their signer may not answer for the certificate, as [rule]
 * decides: their identifiers by the identifier of the certificate. An answer whose signer DSS does not know
 * is among them. Refused is what an answer says of one certificate, since one answer may report on several.
 *
 * @param trusted The certificates of the trusted lists and of the user's trust settings.
 */
internal fun DiagnosticData.refusedOcspAnswers(
	rule: OcspResponderRule,
	trusted: ListCertificateSource,
): Map<String, Set<String>> {
	val tokens by lazy {
		usedCertificates.filter { it.binaries != null }.associate { it.id to DSSUtils.loadCertificate(it.binaries) }
	}

	val known by lazy { knownCertificates(tokens.values, trusted) }

	/** Whether the signer of [answer] may answer for [certificate]. */
	fun counts(answer: CertificateRevocationWrapper, certificate: CertificateWrapper): Boolean {
		val signer = answer.signingCertificate?.let { tokens[it.id] } ?: return false
		return rule.mayAnswer(signer, tokens.getValue(certificate.id), known)
	}

	return usedCertificates.associate { certificate ->
		certificate.id to certificate.certificateRevocationData
			.filter { it.revocationType == RevocationType.OCSP && !counts(it, certificate) }
			.map { it.id }.toSet()
	}.filterValues { it.isNotEmpty() }
}

/**
 * The identifiers of the signatures and timestamps that rest on one of the [certificates]: one that signed
 * them or is above the one that did, or for a signature, one behind a timestamp of it.
 */
internal fun DiagnosticData.restingOn(certificates: Set<String>): Set<String> {
	/** Whether one of the certificates is in the chain of this token. */
	fun TokenProxy.restsOnThem(): Boolean =
		(listOfNotNull(signingCertificate) + certificateChain).any { it.id in certificates }

	val timestamps = timestampList.filter { it.restsOnThem() }.map { it.id }.toSet()
	val signatures = signatures.filter { signature ->
		signature.restsOnThem() || signature.timestampList.any { it.id in timestamps }
	}
	return timestamps + signatures.map { it.id }
}
