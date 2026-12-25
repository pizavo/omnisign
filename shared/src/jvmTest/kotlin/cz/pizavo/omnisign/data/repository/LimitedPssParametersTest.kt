package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.Indication
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.RSASSAPSSparams
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import java.io.IOException
import java.security.AlgorithmParameters
import java.security.spec.PSSParameterSpec
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that [LimitedPssParameters] reads the salt of every signature that can be valid and refuses a longer one,
 * and that DSS then takes neither the certificate nor the signature that names it for a good one.
 */
class LimitedPssParametersTest : FunSpec({

	val costly = CostlyDocuments()

	/** Run [block] as an operation does. */
	fun <T> within(block: () -> T): T = DocumentWork(DocumentWorkLimits(1.minutes)).run(block)

	/** The parameters of a signature with a salt of [saltLength] bytes. */
	fun parameters(saltLength: Long): ByteArray {
		val sha256 = AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256, DERNull.INSTANCE)
		val mask = AlgorithmIdentifier(PKCSObjectIdentifiers.id_mgf1, sha256)
		return RSASSAPSSparams(sha256, mask, ASN1Integer(saltLength), ASN1Integer(1)).encoded
	}

	/** The parameters in [encoded], as whatever verifies a signature reads them. */
	fun read(encoded: ByteArray, algorithm: String = "PSS"): PSSParameterSpec = within {
		AlgorithmParameters.getInstance(algorithm, "BC").run {
			init(encoded)
			getParameterSpec(PSSParameterSpec::class.java)
		}
	}

	test("the salt of a signature that can be valid is read") {
		listOf(0, 32, CostlyDocuments.LONGEST_SALT, 1024).forEach {
			withClue(it) { read(parameters(it.toLong())).saltLength shouldBe it }
		}
		read(parameters(32)).run {
			digestAlgorithm shouldBe "SHA-256"
			mgfAlgorithm shouldBe "MGF1"
			trailerField shouldBe 1
		}
	}

	test("a longer salt is refused, whatever the algorithm is called") {
		listOf("PSS", "RSASSA-PSS", "SHA256WITHRSAANDMGF1").forEach { algorithm ->
			listOf(1025L, 1L shl 24, Int.MAX_VALUE.toLong()).forEach {
				withClue("$algorithm $it") {
					shouldThrow<IOException> { read(parameters(it), algorithm) }.message shouldContain "salt"
				}
			}
		}
	}

	test("a signature is good with the longest salt, and not with one that no key has room for") {
		/** What DSS says of the one signature of [document], and which certificates it finds for it. */
		fun judgement(document: ByteArray): List<Any?> = within {
			val signature = PDFDocumentValidator(InMemoryDocument(document))
				.apply { setCertificateVerifier(CommonCertificateVerifier()) }
				.validateDocument().diagnosticData.signatures.single()
			listOf(signature.isSignatureIntact, signature.certificateChain.map { it.certificateDN })
		}

		judgement(costly.saltOf(32)) shouldBe listOf(true, listOf("CN=signer", "CN=salt"))
		judgement(costly.saltOf(CostlyDocuments.LONGEST_SALT)) shouldBe listOf(true, listOf("CN=signer", "CN=salt"))
		judgement(costly.saltOf(1025)) shouldBe listOf(false, listOf("CN=signer"))
	}
})
