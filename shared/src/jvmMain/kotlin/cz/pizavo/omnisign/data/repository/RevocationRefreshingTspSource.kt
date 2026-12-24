package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.model.TimestampBinary
import eu.europa.esig.dss.spi.x509.tsp.TSPSource

/**
 * The timestamp source of a signature or an extension: [source], after each of whose timestamps the revocation
 * data fetched so far is forgotten ([RevocationDownloadBudget.forgetAnswers]). DSS wants revocation data that is
 * newer than the timestamp then, and would otherwise be given what it was given before.
 *
 * @property source Requests the timestamps.
 * @property downloads What the operation has fetched.
 */
class RevocationRefreshingTspSource(
	private val source: TSPSource,
	@Transient private val downloads: RevocationDownloadBudget,
) : TSPSource {

	/** The timestamp [source] gives for [digest]. */
	override fun getTimeStampResponse(digestAlgorithm: DigestAlgorithm, digest: ByteArray): TimestampBinary =
		source.getTimeStampResponse(digestAlgorithm, digest).also { downloads.forgetAnswers() }
}
