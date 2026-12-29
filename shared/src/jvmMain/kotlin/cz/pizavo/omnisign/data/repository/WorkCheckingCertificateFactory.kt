package cz.pizavo.omnisign.data.repository

import org.bouncycastle.jcajce.provider.asymmetric.x509.CertificateFactory
import java.io.InputStream
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Reads certificates as BouncyCastle's own factory does, and has the current [DocumentWork] look at each before
 * anything uses it. What it returns goes on checking the work (see [WorkCheckingCertificate]). DSS reads every
 * certificate through it, wherever a document or a download holds one.
 *
 * Nothing ends the reading itself, and it can take long too, as BouncyCastle, from 1.87 on, writes the identifiers
 * of the extensions in decimal meanwhile. So the work has to have time left for the slowest certificates of that
 * size before any is read. DSS hands them over in memory, where a stream knows how many bytes are left.
 */
class WorkCheckingCertificateFactory : CertificateFactory() {

	override fun engineGenerateCertificate(input: InputStream): Certificate =
		checked(super.engineGenerateCertificate(checked(input)))

	override fun engineGenerateCertificates(input: InputStream): Collection<*> =
		super.engineGenerateCertificates(checked(input)).map { checked(it as Certificate) }

	/** [input], unless reading what is left in it could take longer than the document may. */
	private fun checked(input: InputStream): InputStream {
		DocumentWork.current()?.check(ahead = (NANOSECONDS_PER_BYTE * input.available()).nanoseconds)
		return input
	}

	/** [certificate] as this factory returns it, unless working with it would take longer than the document may. */
	private fun checked(certificate: Certificate): Certificate {
		DocumentWork.current()?.checkBeforeReading(certificate.encoded)
		return WorkCheckingCertificate(certificate as X509Certificate)
	}

	companion object {
		/** About how long it takes to read one byte at the most, as part of the longest identifier there can be. */
		private const val NANOSECONDS_PER_BYTE = 2_700.0
	}
}
