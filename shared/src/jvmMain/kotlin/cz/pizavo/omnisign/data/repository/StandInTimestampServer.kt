package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.trust.certFingerprint
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import eu.europa.esig.dss.spi.x509.tsp.KeyEntityTSPSource
import eu.europa.esig.dss.spi.x509.tsp.TSPSource
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * A timestamp server that lives in this process alone, for the extension that a renewal tries in memory before it asks
 * the configured server for a timestamp.
 *
 * Its key is made with the instance and never leaves it, so no document from elsewhere holds a timestamp by it, and
 * nothing that is made with it is ever kept. A verifier that is given [anchor] trusts its certificate directly, and DSS
 * asks for no revocation data for it. So a trial tells what the document and its signers need, but not what the
 * certificate of the configured server does.
 */
internal class StandInTimestampServer {

	private val keys: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(KEY_SIZE) }.generateKeyPair()

	private val certificate: X509Certificate = certify()

	/** What has a verifier trust the certificate of this server. */
	val anchor: ResolvedTrustAnchor = certificate.encoded.let { der ->
		ResolvedTrustAnchor(certFingerprint(der), TrustedCertificateType.TSA, der)
	}

	/** Gives the timestamps of this server for a digest of the SHA-2 family. They state the time they are asked for. */
	val source: TSPSource =
		KeyEntityTSPSource(keys.private, certificate, listOf(certificate)).apply { setTsaPolicy(POLICY) }

	/**
	 * A certificate for [keys] that is good for timestamps alone, as DSS takes them from no other. It names an issuer
	 * of its own, because DSS treats a certificate that issued itself differently from one of a real server.
	 */
	private fun certify(): X509Certificate {
		val now = Clock.System.now()
		val builder = JcaX509v3CertificateBuilder(
			X500Name("CN=OmniSign Stand-in Authority"), BigInteger.ONE,
			Date((now - 1.days).toEpochMilliseconds()), Date((now + VALIDITY).toEpochMilliseconds()),
			X500Name("CN=OmniSign Stand-in Timestamp Server"), keys.public,
		).addExtension(Extension.extendedKeyUsage, true, ExtendedKeyUsage(KeyPurposeId.id_kp_timeStamping))
		return JcaX509CertificateConverter()
			.getCertificate(builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(keys.private)))
	}

	private companion object {
		/** The size of [keys] in bits. */
		const val KEY_SIZE = 256

		/** The policy the timestamps name, from the range of identifiers that is set aside for examples. */
		const val POLICY = "2.999.1"

		/** So long that nothing in a trial ever falls due for the sake of this server. */
		val VALIDITY = 36_500.days
	}
}
