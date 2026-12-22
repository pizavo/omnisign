package cz.pizavo.omnisign.data.repository

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature
import org.bouncycastle.cms.CMSProcessableByteArray
import org.bouncycastle.cms.CMSSignedDataGenerator
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoGeneratorBuilder
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Calendar

/**
 * A one-page PDF signed with the committed test signer's key whose signature carries no certificate,
 * as a faulty signing program can leave one. DSS then finds no signing certificate for it, and so none
 * of the dates it would read from that certificate.
 */
internal fun pdfSignedWithoutCertificate(): ByteArray {
	val password = "test1234".toCharArray()
	val keyStore = KeyStore.getInstance("PKCS12").apply {
		val stream = DssValidationRepository::class.java.getResourceAsStream("/e2e/signer.test.p12")
			?: error("Missing test fixture /e2e/signer.test.p12")
		stream.use { load(it, password) }
	}
	val alias = keyStore.aliases().nextElement()
	val key = keyStore.getKey(alias, password) as PrivateKey
	val certificate = keyStore.getCertificate(alias) as X509Certificate
	val signature = PDSignature().apply {
		setFilter(PDSignature.FILTER_ADOBE_PPKLITE)
		setSubFilter(PDSignature.SUBFILTER_ETSI_CADES_DETACHED)
		signDate = Calendar.getInstance()
	}
	val unsigned = ByteArrayOutputStream()
	PDDocument().use { document ->
		document.addPage(PDPage())
		document.save(unsigned)
	}
	val signed = ByteArrayOutputStream()
	Loader.loadPDF(unsigned.toByteArray()).use { document ->
		document.addSignature(signature) { content ->
			val generator = CMSSignedDataGenerator().apply {
				addSignerInfoGenerator(JcaSimpleSignerInfoGeneratorBuilder().build("SHA256withRSA", key, certificate))
			}
			generator.generate(CMSProcessableByteArray(content.readBytes()), false).encoded
		}
		document.saveIncremental(signed)
	}
	return signed.toByteArray()
}
