package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.enumerations.SignatureLevel as DssSignatureLevel
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.Policy
import eu.europa.esig.dss.model.SignatureValue
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AccessDescription
import org.bouncycastle.asn1.x509.AuthorityInformationAccess
import org.bouncycastle.asn1.x509.CRLDistPoint
import org.bouncycastle.asn1.x509.DistributionPoint
import org.bouncycastle.asn1.x509.DistributionPointName
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant

/**
 * Verifies which of the addresses a document names a validation sends a request to, and how many, with the
 * verifier [DssServiceFactory] builds and a PDF whose signing certificate comes from an unknown authority.
 *
 * The certificate names addresses for its issuer, an OCSP responder and a revocation list, and the
 * signature names one for its signature policy, all on one server on the loopback interface.
 */
class DocumentNamedAddressesTest : FunSpec({

	/**
	 * A PDF signed under a policy at `/policy` on the server [base], with a certificate that names
	 * [ISSUER_ADDRESSES] addresses there for its issuer, `/ocsp` and `/ca.crl`.
	 */
	fun signedPdf(base: String): ByteArray {
		val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
		val now = Clock.System.now()
		fun address(path: String) = GeneralName(GeneralName.uniformResourceIdentifier, "$base/$path")
		val issuers = List(ISSUER_ADDRESSES) {
			AccessDescription(AccessDescription.id_ad_caIssuers, address("issuer/$it"))
		}
		val builder = JcaX509v3CertificateBuilder(
			X500Name("CN=Unknown Authority"),
			BigInteger.valueOf(System.nanoTime()),
			Date.from((now - 1.days).toJavaInstant()),
			Date.from((now + 365.days).toJavaInstant()),
			X500Name("CN=Signer"),
			keyPair.public,
		).addExtension(
			Extension.authorityInfoAccess,
			false,
			AuthorityInformationAccess(
				(issuers + AccessDescription(AccessDescription.id_ad_ocsp, address("ocsp"))).toTypedArray()
			),
		).addExtension(
			Extension.cRLDistributionPoints,
			false,
			CRLDistPoint(
				arrayOf(DistributionPoint(DistributionPointName(GeneralNames(address("ca.crl"))), null, null))
			),
		)
		val issuerKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private
		val certificate = CertificateToken(
			JcaX509CertificateConverter()
				.getCertificate(builder.build(JcaContentSignerBuilder("SHA256withRSA").build(issuerKey)))
		)
		val parameters = PAdESSignatureParameters().apply {
			signingCertificate = certificate
			certificateChain = listOf(certificate)
			signatureLevel = DssSignatureLevel.PAdES_BASELINE_B
			digestAlgorithm = DigestAlgorithm.SHA256
			bLevel().signaturePolicy = Policy().apply {
				id = "1.3.6.1.4.1.99999.2"
				digestAlgorithm = DigestAlgorithm.SHA256
				digestValue = ByteArray(32)
				spuri = "$base/policy"
			}
		}
		val unsigned = ByteArrayOutputStream()
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(unsigned)
		}
		val service = PAdESService(CommonCertificateVerifier(true)).apply {
			setPdfObjFactory(PdfBoxNativeObjectFactory())
		}
		val document = InMemoryDocument(unsigned.toByteArray())
		val signature = Signature.getInstance("SHA256withRSA").run {
			initSign(keyPair.private)
			update(service.getDataToSign(document, parameters).bytes)
			SignatureValue(SignatureAlgorithm.RSA_SHA256, sign())
		}
		return service.signDocument(document, parameters, signature).openStream().use { it.readBytes() }
	}

	/** Validate [pdf] as the desktop app and the CLI do, which may reach the loopback interface. */
	suspend fun validate(pdf: ByteArray) = DssValidationRepository(
		DssServiceFactory(
			mockk<CredentialStore>(relaxed = true),
			aiaFetchPolicy = AiaFetchPolicy(allowPrivateAddresses = true),
		),
		FileTrustStore(tempdir().toPath()),
		DssWarningSanitizer(),
		DocumentInputErrorDetector(),
	).validateDocument(
		ValidationParameters(
			inputBytes = pdf,
			inputName = "signed.pdf",
			resolvedConfig = ResolvedConfig(
				hashAlgorithm = HashAlgorithm.SHA256,
				encryptionAlgorithm = null,
				signatureLevel = SignatureLevel.PADES_BASELINE_B,
				timestampServer = null,
				ocsp = OcspConfig(timeout = TIMEOUT_MILLIS),
				crl = CrlConfig(timeout = TIMEOUT_MILLIS),
				validation = ValidationConfig(checkRevocation = true, useEuLotl = false),
			),
		)
	).shouldBeRight()

	test("a validation asks five addresses for an unknown issuer, once each, and nothing else the document names") {
		val requests = CopyOnWriteArrayList<String>()
		val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
			createContext("/") { exchange ->
				requests += "${exchange.requestURI}"
				exchange.sendResponseHeaders(404, -1)
				exchange.close()
			}
			start()
		}
		try {
			val report = validate(signedPdf("http://127.0.0.1:${server.address.port}"))

			requests shouldContainExactly List(5) { "/issuer/$it" }
			report.signatures shouldHaveSize 1
			report.signatures.single().indication shouldBe ValidationIndication.INDETERMINATE
		} finally {
			server.stop(0)
		}
	}

	test("a validation asks a server that never answers once") {
		SilentServer().use { silent ->
			validate(signedPdf(silent.url)).signatures shouldHaveSize 1

			eventually(5.seconds) { silent.accepted shouldBe 1 }
		}
	}
}) {
	companion object {
		/** How many addresses the signing certificate names for its issuer. */
		private const val ISSUER_ADDRESSES = 12

		/** The timeout of the validation's requests, in milliseconds. */
		private const val TIMEOUT_MILLIS = 600
	}
}
