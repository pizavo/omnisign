package cz.pizavo.omnisign.e2e

import cz.pizavo.omnisign.data.repository.DssServiceFactory
import cz.pizavo.omnisign.data.repository.WorkCheckingRevocationDataVerifier
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier

/**
 * Give this verifier, which a spec builds itself, what each one that [DssServiceFactory] builds has: it trusts
 * [anchors] too, besides what it trusts already, and it has a rule of its own that says which certificate needs
 * revocation data.
 *
 * A mock of the factory that reads or extends a document for a renewal has to hand its verifier through here, with the
 * anchors it is called with. A renewal first tries an extension with the timestamps of a server that nobody else
 * trusts, and names the certificate of that server among them. It also asks the rule, which DSS leaves out of a
 * verifier, whether a signature leads to nothing trusted.
 */
internal fun CommonCertificateVerifier.withFactoryTrust(anchors: List<ResolvedTrustAnchor>): CommonCertificateVerifier =
	apply {
		revocationDataVerifier = WorkCheckingRevocationDataVerifier()
		DssServiceFactory.buildTrustedCertSource(anchors)?.let { addTrustedCertSources(it) }
	}
