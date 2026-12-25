package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.TrustStore
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.security.cert.X509Certificate
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies which certificates without an issuer are named to the user, and by which name, first by
 * [holdersWithoutIssuer] itself and then in what a signature and an extension report.
 *
 * The signers of [LoopbackSigning] are issued by an authority whose own issuer is in no key store and in no
 * document, as with a private authority that hands out its certificates without its root. DSS then logs that it
 * found no issuer for the authority's certificate at every level, even when the user trusts that certificate.
 */
class HoldersWithoutIssuerTest : FunSpec({

	timeout = 5.minutes.inWholeMilliseconds

	val scene = autoClose(LoopbackSigning(tempdir()))
	val signer = scene.signer("OmniSign Test Signer")
	val config = ResolvedConfig.resolve(scene.global(), null, null).shouldBeRight()

	/** The certificate as DSS holds it. */
	fun X509Certificate.token() = CertificateToken(this)

	/** A verifier that trusts [trusted]. */
	fun verifierTrusting(vararg trusted: X509Certificate) = CommonCertificateVerifier(true).apply {
		setTrustedCertSources(CommonTrustedCertificateSource().apply { trusted.forEach { addCertificate(it.token()) } })
	}

	/** What [signer] signing a blank document at [level] with the anchors of [trustStore] gives. */
	suspend fun signed(level: SignatureLevel, trustStore: TrustStore) =
		scene.signing(signer, trustStore).signDocument(scene.parameters(signer, level, config = config)).shouldBeRight()

	/** The warnings that extending [document] to [level] with the anchors of [trustStore] gives. */
	suspend fun extensionWarnings(document: ByteArray, level: SignatureLevel, trustStore: TrustStore) =
		scene.archiving(trustStore).extendDocument(
			ArchivingParameters(
				inputBytes = document, inputName = "contract.pdf", targetLevel = level, resolvedConfig = config,
			),
		).shouldBeRight().annotatedWarnings

	/** The one warning that the issuer of the signers' authority was not found. */
	val authorityLacksIssuer = AnnotatedWarning(
		LocalizableText.of(MessageKey.WARNING_ISSUER_NOT_FOUND, "OmniSign Test Signer CA"),
		listOf(scene.signerCa.token().dssIdAsString),
		mapOf(scene.signerCa.token().dssIdAsString to "OmniSign Test Signer CA"),
	)

	/** Those of these warnings that are about a missing issuer, in DSS's words or in OmniSign's. */
	fun List<AnnotatedWarning>.aboutIssuers() = filter {
		"Issuer not found" in it.summary.english() ||
			(it.summary as? LocalizableText.Keyed)?.key == MessageKey.WARNING_ISSUER_NOT_FOUND
	}

	test("a certificate at hand is named by its holder, without the document being read") {
		val certificate = scene.signerCa.token()

		holdersWithoutIssuer(setOf(certificate.dssIdAsString), verifierTrusting(), listOf(certificate)) {
			error("The certificate is at hand.")
		} shouldBe mapOf(certificate.dssIdAsString to IssuerlessCertificate("OmniSign Test Signer CA"))
	}

	test("a certificate only the document holds is named by its holder, and one in neither place by its identifier") {
		val authority = scene.signerCa.token()
		val timestamps = scene.timestampCa.token()

		holdersWithoutIssuer(
			setOf(timestamps.dssIdAsString, authority.dssIdAsString, "C-AAAA1111"),
			verifierTrusting(),
			listOf(authority),
		) { listOf(timestamps) } shouldBe mapOf(
			timestamps.dssIdAsString to IssuerlessCertificate("OmniSign Test Timestamp CA"),
			authority.dssIdAsString to IssuerlessCertificate("OmniSign Test Signer CA"),
			"C-AAAA1111" to IssuerlessCertificate("C-AAAA1111"),
		)
	}

	test("the chain of a signer or a timestamp server without an issuer holds no authority") {
		val authority = scene.signerCa.token()
		val own = signer.certificate.token()
		val other = scene.signer("OmniSign Other Signer", keySize = 2048).certificate.token()
		val server = scene.timestampServer.certificate.token()
		val all = listOf(authority, own, other, server)

		/** The certificates of [all] whose chain holds no authority when those of [known] are at hand. */
		fun withoutAuthority(known: List<CertificateToken>) =
			holdersWithoutIssuer(all.map { it.dssIdAsString }.toSet(), verifierTrusting(), known) { all }
				.filterValues { it.isWithoutAuthority }.keys

		withoutAuthority(known = emptyList()) shouldBe setOf(own, other, server).map { it.dssIdAsString }.toSet()
		withoutAuthority(known = listOf(own)) shouldBe setOf(own, server).map { it.dssIdAsString }.toSet()
	}

	test("a trusted certificate is left out, as nobody needs its issuer") {
		val authority = scene.signerCa.token()
		val timestamps = scene.timestampCa.token()

		holdersWithoutIssuer(
			setOf(authority.dssIdAsString, timestamps.dssIdAsString), verifierTrusting(scene.signerCa),
		) { listOf(authority, timestamps) }.keys shouldBe setOf(timestamps.dssIdAsString)
	}

	test("the certificates of a document are those of its signatures and of its timestamps") {
		val document = signed(SignatureLevel.PADES_BASELINE_T, scene.trusting()).outputBytes

		certificatesIn(document, PdfBoxNativeObjectFactory()).map { it.certificate } shouldContainAll
			listOf(signer.certificate, scene.signerCa, scene.timestampServer.certificate)
	}

	test("a document is read with the object factory it is handed, which limits what a document may unpack to") {
		val document = signed(SignatureLevel.PADES_BASELINE_B, scene.trusting()).outputBytes
		val refusing = mockk<IPdfObjFactory> {
			every { newPAdESSignatureService() } throws IllegalStateException("The document unpacks to too much.")
		}

		certificatesIn(document, PdfBoxNativeObjectFactory()) shouldHaveAtLeastSize 1
		certificatesIn(document, refusing).shouldBeEmpty()
	}

	test("a document that cannot be read has no certificates") {
		certificatesIn("no PDF".toByteArray(), PdfBoxNativeObjectFactory()).shouldBeEmpty()
	}

	listOf(SignatureLevel.PADES_BASELINE_B, SignatureLevel.PADES_BASELINE_T).forEach { level ->
		test("a ${level.name} signature names the authority whose issuer was not found, once") {
			signed(level, scene.trusting()).annotatedWarnings shouldContainExactly listOf(authorityLacksIssuer)
		}
	}

	test("a signature says nothing about the issuer of an authority the user trusts") {
		val trusting = scene.trusting(scene.signerCa, scene.timestampCa)

		signed(SignatureLevel.PADES_BASELINE_B, trusting).annotatedWarnings.shouldBeEmpty()
		signed(SignatureLevel.PADES_BASELINE_LTA, trusting).annotatedWarnings.aboutIssuers().shouldBeEmpty()
	}

	test("an extension names the authority by the certificate in the document") {
		val document = signed(SignatureLevel.PADES_BASELINE_B, scene.trusting()).outputBytes

		extensionWarnings(document, SignatureLevel.PADES_BASELINE_T, scene.trusting()) shouldContainExactly
			listOf(authorityLacksIssuer)
	}

	test("an extension that says that a chain is untrusted does not say again that its issuer was not found") {
		val document = signed(SignatureLevel.PADES_BASELINE_B, scene.trusting()).outputBytes

		val warnings = extensionWarnings(document, SignatureLevel.PADES_BASELINE_LT, scene.trusting())

		warnings.first().affectedIds shouldContain scene.signerCa.token().dssIdAsString
		warnings.aboutIssuers().shouldBeEmpty()
	}

	test("an extension says nothing about the issuers of authorities the user trusts") {
		val trusting = scene.trusting(scene.signerCa, scene.timestampCa)
		val document = signed(SignatureLevel.PADES_BASELINE_B, trusting).outputBytes

		extensionWarnings(document, SignatureLevel.PADES_BASELINE_LTA, trusting).aboutIssuers().shouldBeEmpty()
	}
})
