package cz.pizavo.omnisign.data.repository

import org.bouncycastle.jcajce.provider.asymmetric.x509.CertificateFactory
import java.io.InputStream
import java.security.cert.Certificate

/**
 * Reads certificates as BouncyCastle's own factory does, and has the current [DocumentWork] look at each before
 * anything uses it. DSS reads every certificate through it, wherever a document or a download holds one.
 */
class WorkCheckingCertificateFactory : CertificateFactory() {

	override fun engineGenerateCertificate(input: InputStream): Certificate =
		super.engineGenerateCertificate(input).also(::check)

	override fun engineGenerateCertificates(input: InputStream): Collection<*> =
		super.engineGenerateCertificates(input).onEach { check(it as Certificate) }

	/** Throw when working with [certificate] would take longer than the document may. */
	private fun check(certificate: Certificate) {
		DocumentWork.current()?.checkBeforeReading(certificate.encoded)
	}
}
