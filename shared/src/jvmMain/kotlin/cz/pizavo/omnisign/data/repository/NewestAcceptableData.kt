package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.CertificateRevocationWrapper
import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.i18n.I18nProvider
import eu.europa.esig.dss.model.policy.ValidationPolicy
import eu.europa.esig.dss.validation.process.bbb.xcv.crs.CertificateRevocationSelector
import java.util.Locale

/**
 * Finds what a verdict of DSS under [policy] goes by for a certificate in this data: the newest of its revocation
 * data that DSS accepts, or `null` when it accepts none. DSS chooses it itself, once for each certificate.
 */
internal fun DiagnosticData.newestAcceptableData(
	policy: ValidationPolicy,
): (CertificateWrapper) -> CertificateRevocationWrapper? {
	val chosen = mutableMapOf<String, CertificateRevocationWrapper?>()
	return { certificate ->
		if (certificate.id !in chosen) {
			val selector =
				CertificateRevocationSelector(I18nProvider(Locale.ENGLISH), certificate, validationDate, policy)
			selector.execute()
			chosen[certificate.id] = selector.latestAcceptableCertificateRevocation
		}
		chosen[certificate.id]
	}
}
