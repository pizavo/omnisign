package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.client.http.DataLoader
import eu.europa.esig.dss.spi.x509.aia.DefaultAIASource
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicBoolean

private val logger = KotlinLogging.logger {}

/**
 * DSS's [DefaultAIASource], which asks the addresses a certificate names for its issuer one after another
 * until one answers, held to the first [maxAddresses] of them.
 *
 * A certificate names one or two such addresses, and the document's maker can put any number of them into
 * one. The limit keeps such a certificate from using up what the whole operation may download
 * ([AiaDownloadBudget]) and leaving nothing for the others in the document. An address the certificate
 * repeats, and one of a protocol the source does not accept, does not count.
 *
 * @param dataLoader Downloads the addresses.
 * @property maxAddresses How many addresses of one certificate are asked.
 */
class BoundedAiaSource(
	dataLoader: DataLoader,
	private val maxAddresses: Int = MAX_ADDRESSES_PER_CERTIFICATE,
) : DefaultAIASource(dataLoader) {

	private val warned = AtomicBoolean()

	/**
	 * The first [maxAddresses] of the addresses [certificateToken] names for its issuer. The first time
	 * the source leaves any out, it logs a warning.
	 */
	override fun getCAIssuersUrls(certificateToken: CertificateToken): List<String> {
		val urls = super.getCAIssuersUrls(certificateToken).distinct()
		if (urls.size > maxAddresses && !warned.getAndSet(true)) {
			logger.warn {
				"A certificate in this document names ${urls.size} addresses for its issuer. Only the first " +
						"$maxAddresses of each certificate are asked."
			}
		}
		return urls.take(maxAddresses)
	}

	companion object {
		/** Default [maxAddresses], more than twice what certificates name. */
		const val MAX_ADDRESSES_PER_CERTIFICATE = 5
	}
}
