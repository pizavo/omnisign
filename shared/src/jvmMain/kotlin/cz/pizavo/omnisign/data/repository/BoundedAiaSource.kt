package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.client.http.DataLoader
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import eu.europa.esig.dss.spi.x509.aia.DefaultAIASource
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicBoolean

private val logger = KotlinLogging.logger {}

/**
 * The logger of [DefaultAIASource]. [BoundedAiaSource] reports an address that failed through it, in DSS's
 * own words, as [DssLogCapture] collects what an operation warns of from DSS's loggers only.
 */
private val dssLogger = KotlinLogging.logger(DefaultAIASource::class.java.name)

/**
 * DSS's [DefaultAIASource], which asks the addresses a certificate names for its issuer one after another
 * until one answers, held to the first [maxAddresses] of them and to answers of at most [maxCertificates]
 * certificates.
 *
 * A certificate names one or two such addresses, and the document's maker can put any number of them into
 * one. The limit keeps such a certificate from using up what the whole operation may download
 * ([AiaDownloadBudget]) and leaving nothing for the others in the document. An address the certificate
 * repeats, and one of a protocol the source does not accept, does not count.
 *
 * DSS keeps every certificate of an answer for each certificate that names its address, unless one of them
 * is the issuer. Reading the answer anew each time would therefore cost time and memory for as many copies as
 * the document holds such certificates. So the source reads an answer once and hands out the same tokens
 * every time, which DSS allows: what it notes on a token, the address it came from, who signed it and
 * whether that signature is intact, is the same for all of them. An answer that cannot be read is not read
 * again either, and one with more than [maxCertificates] certificates is not used: like any download that
 * fails, it leads to the next address of the certificate. A source therefore serves one document operation,
 * as its data loader does.
 *
 * @param dataLoader Downloads the addresses. It remembers those that failed, so the source does not.
 * @property maxAddresses How many addresses of one certificate are asked.
 * @property maxCertificates How many certificates one answer may hold.
 */
class BoundedAiaSource(
	dataLoader: DataLoader,
	private val maxAddresses: Int = MAX_ADDRESSES_PER_CERTIFICATE,
	private val maxCertificates: Int = MAX_CERTIFICATES_PER_ANSWER,
) : DefaultAIASource(dataLoader) {

	private val warned = AtomicBoolean()
	private val warnedOfLargeAnswer = AtomicBoolean()
	private val answers = mutableMapOf<String, Result<Set<CertificateToken>>>()

	/**
	 * The certificates that the first of the addresses in [certificateToken] to give a usable answer holds,
	 * or none when no address does. Each address that fails is logged as DSS logs it.
	 */
	@Synchronized
	override fun getCertificatesByAIA(certificateToken: CertificateToken): Set<CertificateToken> =
		getCAIssuersUrls(certificateToken).firstNotNullOfOrNull { url ->
			try {
				certificatesAt(url)
			} catch (e: Exception) {
				dssLogger.warn { "Unable to retrieve AIA certificates with URL '$url' : ${e.message}" }
				null
			}
		}.orEmpty()

	/**
	 * The certificates in the answer of [url], or the failure to read it, from memory once it has answered.
	 *
	 * @throws DSSExternalResourceException When the download fails, or the answer holds too many certificates.
	 */
	private fun certificatesAt(url: String): Set<CertificateToken> {
		val answer = answers[url] ?: executeCAIssuersRequest(url).let { bytes -> runCatching { read(bytes, url) } }
			.also { answers[url] = it }
		return answer.getOrThrow()
	}

	/**
	 * The certificates in [bytes], the answer of [url], each marked with that address, as DSS marks them.
	 *
	 * @throws DSSExternalResourceException When they are more than [maxCertificates]. The first time, the
	 *   source logs a warning.
	 */
	private fun read(bytes: ByteArray, url: String): Set<CertificateToken> {
		val certificates = DSSUtils.loadCertificateFromP7c(bytes)
		if (certificates.size > maxCertificates) {
			val reason = "the answer holds ${certificates.size} certificates, more than the $maxCertificates it may"
			if (!warnedOfLargeAnswer.getAndSet(true)) {
				logger.warn {
					"An issuer download for this document is not used: $reason. A certificate chain that lacks an " +
							"issuer stays incomplete."
				}
			}
			throw DSSExternalResourceException(reason)
		}
		return certificates.onEach { it.sourceURL = url }.toSet()
	}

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

		/**
		 * Default [maxCertificates]. An authority publishes its issuer as a single certificate or in a file of a
		 * few. The longest such files hold a few dozen: those of a bridge authority, such as the one of the US
		 * Federal PKI, which list the certificates other authorities have issued to it. A hundred leaves room
		 * for them, while the largest answer [AiaDataLoader] accepts could hold thousands of small certificates.
		 */
		const val MAX_CERTIFICATES_PER_ANSWER = 100
	}
}
