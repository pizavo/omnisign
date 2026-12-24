package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier

/**
 * Result of building a [CommonCertificateVerifier] with optional trusted-list wiring.
 *
 * @property verifier The fully configured certificate verifier.
 * @property tlWarnings Non-fatal, localizable warnings from trusted-list loading (e.g., unreachable
 *   TL hosts). The validation report and the results of signing and archiving hand them on by key, so
 *   that a frontend shows them in its user's language.
 * @property revocationDownloads What the operation the verifier serves has fetched of revocation data, and
 *   whether it left some out because the document needs too much of it.
 */
data class CertificateVerifierResult(
	val verifier: CommonCertificateVerifier,
	val tlWarnings: List<LocalizableText> = emptyList(),
	val revocationDownloads: RevocationDownloadBudget = RevocationDownloadBudget(),
)
