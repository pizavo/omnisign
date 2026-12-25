package cz.pizavo.omnisign.data.repository

import org.bouncycastle.jcajce.provider.asymmetric.x509.CertificateFactory
import java.io.InputStream
import java.security.cert.Certificate
import java.security.cert.X509Certificate

/**
 * Reads certificates as BouncyCastle's own factory does, and has the current [DocumentWork] look at each before
 * anything uses it. What it returns goes on checking the work (see [WorkCheckingCertificate]). DSS reads every
 * certificate through it, wherever a document or a download holds one.
 */
class WorkCheckingCertificateFactory : CertificateFactory() {

	override fun engineGenerateCertificate(input: InputStream): Certificate =
		checked(super.engineGenerateCertificate(input))

	override fun engineGenerateCertificates(input: InputStream): Collection<*> =
		super.engineGenerateCertificates(input).map { checked(it as Certificate) }

	/** [certificate] as this factory returns it, unless working with it would take longer than the document may. */
	private fun checked(certificate: Certificate): Certificate {
		DocumentWork.current()?.checkBeforeReading(certificate.encoded)
		return WorkCheckingCertificate(certificate as X509Certificate)
	}
}
