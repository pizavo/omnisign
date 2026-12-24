package cz.pizavo.omnisign.ades.policy

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.Indication
import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.enumerations.SubIndication
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.PAdESTimestampParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.service.http.commons.TimestampDataLoader
import eu.europa.esig.dss.service.tsp.OnlineTSPSource
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.crl.ExternalResourcesCRLSource
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import eu.europa.esig.dss.validation.SignedDocumentValidator
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Date

/**
 * Verifies with a real validation that an expiration date the user sets decides about a timestamp also
 * under a policy file that gives timestamps an expiration table of their own: the verdict is the one a
 * policy with a single table leads to.
 */
class PolicySectionValidationTest : FunSpec({

	val password = "test1234"

	/** The bytes of the committed end-to-end fixture [name]. */
	fun fixture(name: String): ByteArray =
		PolicySectionValidationTest::class.java.getResourceAsStream("/e2e/$name")!!.use { it.readBytes() }

	val root = KeyStore.getInstance("PKCS12")
		.apply { load(fixture("ca.test.p12").inputStream(), password.toCharArray()) }
	val rootAlias = root.aliases().nextElement()
	val rootCertificate = root.getCertificate(rootAlias) as X509Certificate
	val pki = TestPki(rootCertificate, root.getKey(rootAlias, password.toCharArray()) as PrivateKey)

	/** The time [days] days from now, or before now when negative. */
	fun day(days: Int) = Date(System.currentTimeMillis() + days * 86_400_000L)

	val verifier = CommonCertificateVerifier(true).apply {
		setTrustedCertSources(
			CommonTrustedCertificateSource().apply {
				addCertificate(DSSUtils.loadCertificate(rootCertificate.encoded))
			},
		)
		crlSource = ExternalResourcesCRLSource(InMemoryDocument(pki.buildCrl(day(0), day(30)).encoded))
	}

	/** A document of one page with a signature timestamp, the only thing in it made with SHA-384. */
	fun signedDocument(): DSSDocument {
		val blank = ByteArrayOutputStream().also { out ->
			PDDocument().use { document ->
				document.addPage(PDPage())
				document.save(out)
			}
		}
		val signer = pki.issueLeaf("Signer", day(-30), day(300))
		val tsa = pki.issueLeaf("TSA", day(-30), day(300), timeStamping = true)
		return LocalTestTsa.start(tsa.p12, password).use { server ->
			Pkcs12SignatureToken(signer.p12, KeyStore.PasswordProtection(password.toCharArray())).use { token ->
				val key = token.keys.single()
				val parameters = PAdESSignatureParameters().apply {
					signatureLevel = SignatureLevel.PAdES_BASELINE_T
					digestAlgorithm = DigestAlgorithm.SHA256
					signatureTimestampParameters = PAdESTimestampParameters(DigestAlgorithm.SHA384)
					signingCertificate = key.certificate
					certificateChain = key.certificateChain.toList()
				}
				val service = PAdESService(verifier).apply {
					setPdfObjFactory(PdfBoxNativeObjectFactory())
					setTspSource(OnlineTSPSource(server.url).apply { setDataLoader(TimestampDataLoader()) })
				}
				val document = InMemoryDocument(blank.toByteArray())
				val value = token.sign(service.getDataToSign(document, parameters), parameters.digestAlgorithm, key)
				InMemoryDocument(service.signDocument(document, parameters, value).openStream().use { it.readBytes() })
			}
		}
	}

	/** What DSS makes of the timestamp of [document] under the policy [file] with [constraints] applied. */
	fun timestampVerdict(
		document: DSSDocument,
		file: File?,
		constraints: AlgorithmConstraintsConfig,
	): Pair<Indication, SubIndication?> {
		val report = SignedDocumentValidator.fromDocument(document)
			.apply { setCertificateVerifier(verifier) }
			.validateDocument(AdESPolicy().load(file, constraints))
			.simpleReport
		val timestamp = report.getSignatureTimestamps(report.firstSignatureId).single().id
		return report.getIndication(timestamp) to report.getSubIndication(timestamp)
	}

	test("a date the user sets decides about a timestamp also where the policy dates its algorithms apart") {
		val xml = AdESPolicy::class.java.getResource("/policy/constraint.xml")!!.readText()
		val table = Regex("<AlgoExpirationDate .*?</AlgoExpirationDate>", RegexOption.DOT_MATCHES_ALL).find(xml)!!.value
		val timestampSection = xml.substringAfter("<Timestamp>").substringBefore("</Timestamp>")
		val ownTable = timestampSection.replace("<Cryptographic />", "<Cryptographic>$table</Cryptographic>")
		val file = tempfile(suffix = ".xml").apply { writeText(xml.replace(timestampSection, ownTable)) }
		val expired = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.FAIL,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
			expirationDateOverrides = mapOf("SHA384" to "2020-01-01"),
		)
		val document = signedDocument()

		listOf(null, file).map { timestampVerdict(document, it, AlgorithmConstraintsConfig()) } shouldBe
			List(2) { Indication.PASSED to null }
		listOf(null, file).map { timestampVerdict(document, it, expired) } shouldBe
			List(2) { Indication.INDETERMINATE to SubIndication.CRYPTO_CONSTRAINTS_FAILURE_NO_POE }
	}
})
