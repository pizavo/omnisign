package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.LevelOutcome
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.model.x509.CertificateToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that a signature and an extension that stay below their level because the certificate of an issuer is
 * missing say so with the same sentence, which tells what helps, and that this is all they say of it.
 */
class MissingIssuerTest : FunSpec({

	timeout = 5.minutes.inWholeMilliseconds

	val set = LoopbackSigning(tempdir())
	val lab = RevocationLab { error("No trust store is needed.") }
	afterSpec {
		set.close()
		lab.close()
	}
	val root = lab.authority("OmniSign Test Root CA")
	val middle = lab.authority("OmniSign Test Middle CA", root)
	val whole = lab.certificate("OmniSign Test Signer", middle)
	val alone = lab.withoutIssuers(whole)
	val config = ResolvedConfig.resolve(set.global(), null, null).shouldBeRight()

	/** What signing [document] as [signer] at [level] with the anchors of [trustStore] gives. */
	suspend fun signed(
		signer: TestPki.Leaf,
		level: SignatureLevel,
		trustStore: TrustStore,
		document: ByteArray = set.plainPdf(),
		resolved: ResolvedConfig = config,
	) = set.signing(signer, trustStore).signDocument(set.parameters(signer, level, document, resolved)).shouldBeRight()

	/** What extending [document] to [level] with the anchors of [trustStore] gives. */
	suspend fun extended(document: ByteArray, level: SignatureLevel, trustStore: TrustStore) =
		set.archiving(trustStore).extendDocument(ArchivingParameters(document, "contract.pdf", level, config))
			.shouldBeRight()

	/** The warning that [level] was not reached for want of the issuer of [leaf], whose holder is [name]. */
	fun issuerMissing(leaf: TestPki.Leaf, name: String, level: SignatureLevel): AnnotatedWarning {
		val id = CertificateToken(leaf.certificate).dssIdAsString
		return AnnotatedWarning(
			LocalizableText.of(
				MessageKey.WARNING_LEVEL_ISSUER_MISSING, name, SignatureLevel.PADES_BASELINE_T.name, level.name,
			),
			listOf(id),
			mapOf(id to name),
		)
	}

	/** Check that [warning] is why this result falls short, and the only warning about a certificate chain. */
	fun LevelOutcome.shouldFallShortWith(warning: AnnotatedWarning) {
		levelShortfall shouldBe warning.summary
		annotatedWarnings.first() shouldBe warning
		annotatedWarnings.filter { "chain" in it.summary.english() } shouldContainExactly listOf(warning)
	}

	listOf(SignatureLevel.PADES_BASELINE_LT, SignatureLevel.PADES_BASELINE_LTA).forEach { level ->
		listOf(true, false).forEach { rootTrusted ->
			test("${level.name} without an issuer names that when signing and extending, root trusted: $rootTrusted") {
				val trusted = set.trusting(*listOfNotNull(set.timestampCa, root.certificate.takeIf { rootTrusted })
					.toTypedArray())
				val warning = issuerMissing(whole, "OmniSign Test Signer", level)
				val basic = signed(alone, SignatureLevel.PADES_BASELINE_B, trusted).outputBytes

				signed(alone, level, trusted).shouldFallShortWith(warning)
				extended(basic, level, trusted).shouldFallShortWith(warning)
			}
		}
	}

	test("the message says what is missing and what helps") {
		LocalizableText.of(MessageKey.WARNING_LEVEL_ISSUER_MISSING, "Bob", "PADES_BASELINE_T", "PADES_BASELINE_LT")
			.english() shouldBe "The signature reached level PADES_BASELINE_T, not the PADES_BASELINE_LT asked for, " +
			"because a certificate chain is incomplete: the certificate of the issuer was not found for Bob. Trust " +
			"the certificate of that issuer, or sign with a PKCS#12 file or a token that holds the whole chain, or " +
			"settle for PADES_BASELINE_T."
	}

	test("what the message advises helps: the whole chain when signing, and the trusted issuer when extending") {
		val basic = signed(alone, SignatureLevel.PADES_BASELINE_B, set.trusting(set.timestampCa)).outputBytes

		val full = LoopbackSigning(tempdir()).use { other ->
			other.signing(whole, other.trusting(root.certificate, other.timestampCa))
				.signDocument(other.parameters(whole, SignatureLevel.PADES_BASELINE_LT)).shouldBeRight()
		}
		val extended =
			extended(basic, SignatureLevel.PADES_BASELINE_LT, set.trusting(set.timestampCa, middle.certificate))

		full.achievedLevel shouldBe SignatureLevel.PADES_BASELINE_LT
		full.levelShortfall.shouldBeNull()
		extended.achievedLevel shouldBe SignatureLevel.PADES_BASELINE_LT
		extended.levelShortfall.shouldBeNull()
	}

	test("a timestamp server that sends no issuer is named in the same way") {
		val stamper = lab.certificate("OmniSign Test Stamper", middle, timeStamping = true)
		LocalTestTsa.start(lab.withoutIssuers(stamper).p12, lab.password).use { tsa ->
			val global = set.global().let { it.copy(timestampServer = it.timestampServer?.copy(url = tsa.url)) }
			val signer = set.signer("OmniSign Other Signer", keySize = 2048)

			signed(
				signer, SignatureLevel.PADES_BASELINE_LT, set.trusting(set.signerCa),
				resolved = ResolvedConfig.resolve(global, null, null).shouldBeRight(),
			).shouldFallShortWith(issuerMissing(stamper, "OmniSign Test Stamper", SignatureLevel.PADES_BASELINE_LT))
		}
	}

	test("the missing issuer of a signature the document had before is not why the new one falls short") {
		val trusted = set.trusting(set.signerCa, set.timestampCa)
		val basic = signed(alone, SignatureLevel.PADES_BASELINE_B, trusted).outputBytes
		val signer =
			set.signer("OmniSign Other Signer Without A CRL", crl = LoopbackSigning.MISSING_CRL, keySize = 2048)

		val result = signed(signer, SignatureLevel.PADES_BASELINE_LT, trusted, basic)

		result.levelShortfall?.english().orEmpty() shouldContain "revocation data (CRL/OCSP) that level needs"
		result.annotatedWarnings.map { it.summary } shouldContain
			LocalizableText.of(MessageKey.WARNING_ISSUER_NOT_FOUND, "OmniSign Test Signer")
	}
})
