package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.result.SigningResult
import eu.europa.esig.dss.model.x509.CertificateToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic

/**
 * Verifies that [DssSigningRepository] says when the signature it made is below the level it was asked
 * for: which level the signature reached, which one was asked for, why, and what helps, with the flag on
 * which the desktop and web apps ask before they save. DSS does not fail then: it makes a B-T signature
 * of a B-LT request whose revocation data it could not get.
 *
 * Also verifies that a signature that reached its level says none of it, whatever the level is and
 * whatever signatures the document carried before, not even that revocation data could not be retrieved,
 * which DSS then says all the same.
 */
class DssSigningRepositoryLevelShortfallTest : FunSpec({

	val scene = LoopbackSigning(tempdir())
	afterSpec { scene.close() }

	val signer = scene.signer("OmniSign Test Signer")
	val signerWithoutCrl = scene.signer("OmniSign Test Signer Without A CRL", crl = LoopbackSigning.MISSING_CRL)

	/** Check that this result says, first of all, that [reached] is not the [asked] level, and return that message. */
	fun SigningResult.shouldFallShort(reached: SignatureLevel, asked: SignatureLevel): String {
		signatureLevel shouldBe reached.name
		hasRevocationWarnings.shouldBeTrue()
		return warnings.first().also {
			it shouldContain "The signature reached level ${reached.name}, not the ${asked.name} asked for"
			it shouldContain "or sign at ${reached.name}."
		}
	}

	/** Check that this result reached [level] and says nothing of a shortfall. */
	fun SigningResult.shouldReach(level: SignatureLevel) {
		signatureLevel shouldBe level.name
		hasRevocationWarnings.shouldBeFalse()
		warnings.filter { "asked for" in it }.shouldBeEmpty()
	}

	listOf(PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { level ->
		test("a ${level.name} request whose CRL cannot be fetched reports the B-T it made and the certificate") {
			val result = scene.signing(signerWithoutCrl, scene.trusting(scene.signerCa, scene.timestampCa))
				.signDocument(scene.parameters(signerWithoutCrl, level))
				.shouldBeRight()

			result.shouldFallShort(PADES_BASELINE_T, level) shouldContain "revocation data"
			val reason = result.annotatedWarnings.single { "could not be retrieved" in it.summary.english() }
			reason.summary.english() shouldContain "(CRL/OCSP) could not be retrieved for 1 certificate."
			reason.affectedIds shouldBe listOf(CertificateToken(signerWithoutCrl.certificate).dssIdAsString)
		}
	}

	test("a B-LT request under a chain that leads to no trusted certificate says so and what helps") {
		val result = scene.signing(signer, scene.trusting())
			.signDocument(scene.parameters(signer, PADES_BASELINE_LT))
			.shouldBeRight()

		val shortfall = result.shouldFallShort(PADES_BASELINE_T, PADES_BASELINE_LT)
		shortfall shouldContain "ends at no trusted certificate"
		shortfall shouldContain "Trust the certificate authority"
		val signerId = CertificateToken(signer.certificate).dssIdAsString
		result.annotatedWarnings.first().affectedIds shouldContain signerId
		result.annotatedWarnings.first().idNames[signerId].shouldNotBeNull() shouldContain "OmniSign Test Signer"
		result.warnings.forEach { it shouldNotContain "This is expected when no trusted list is configured" }
	}

	test("a B-LT request whose timestamp server alone is not trusted names the chain as the reason too") {
		val result = scene.signing(signer, scene.trusting(scene.signerCa))
			.signDocument(scene.parameters(signer, PADES_BASELINE_LT))
			.shouldBeRight()

		result.shouldFallShort(PADES_BASELINE_T, PADES_BASELINE_LT) shouldContain "ends at no trusted certificate"
	}

	test("a B-LT request with revocation checking off reports the B-T it made") {
		val global = scene.global(validation = ValidationConfig(checkRevocation = false))

		val result = scene.signing(signer, scene.trusting(scene.signerCa, scene.timestampCa))
			.signDocument(
				scene.parameters(
					signer, PADES_BASELINE_LT, config = ResolvedConfig.resolve(global, null, null).shouldBeRight(),
				)
			)
			.shouldBeRight()

		result.shouldFallShort(PADES_BASELINE_T, PADES_BASELINE_LT) shouldContain "revocation checking"
	}

	test("a level that comes from the profile is compared as one that the request names is") {
		val config = ResolvedConfig.resolve(
			scene.global(), ProfileConfig(name = "archive", signatureLevel = PADES_BASELINE_LT), null,
		).shouldBeRight()

		scene.signing(signerWithoutCrl, scene.trusting(scene.signerCa, scene.timestampCa))
			.signDocument(scene.parameters(signerWithoutCrl, level = null, config = config))
			.shouldBeRight()
			.shouldFallShort(PADES_BASELINE_T, PADES_BASELINE_LT)
	}

	SignatureLevel.entries.forEach { level ->
		test("a ${level.name} signature that reached its level says nothing of a shortfall") {
			scene.signing(signer, scene.trusting(scene.signerCa, scene.timestampCa))
				.signDocument(scene.parameters(signer, level))
				.shouldBeRight()
				.shouldReach(level)
		}
	}

	SignatureLevel.entries.forEach { level ->
		test("a ${level.name} signature that reached its level leaves revocation data DSS missed to the raw warnings") {
			val trusted = scene.trusting(scene.signerCa, scene.timestampCa)
			val withoutCrl = scene.signing(signerWithoutCrl, trusted)
				.signDocument(scene.parameters(signerWithoutCrl, PADES_BASELINE_B)).shouldBeRight()

			val result = scene.signing(signer, trusted)
				.signDocument(scene.parameters(signer, level, input = withoutCrl.outputBytes)).shouldBeRight()

			result.shouldReach(level)
			DssWarningSanitizer().sanitize(result.rawWarnings).categories shouldContain
				DssWarningSanitizer.WarningCategory.REVOCATION_NOT_FOUND
			result.warnings.filter { "could not be retrieved" in it }.shouldBeEmpty()
		}
	}

	test("the signatures a document carried before do not count, whether below or above the new one") {
		val trusted = scene.trusting(scene.signerCa, scene.timestampCa, scene.unpublishedAuthority.certificate)
		val stranger = scene.signer(
			"OmniSign Test Second Signer", crl = LoopbackSigning.MISSING_CRL, authority = scene.unpublishedAuthority,
		)
		val basic = scene.signing(signer, trusted)
			.signDocument(scene.parameters(signer, PADES_BASELINE_B)).shouldBeRight()

		val archived = scene.signing(signer, trusted)
			.signDocument(scene.parameters(signer, PADES_BASELINE_LTA, input = basic.outputBytes)).shouldBeRight()
		archived.shouldReach(PADES_BASELINE_LTA)

		scene.signing(stranger, trusted)
			.signDocument(scene.parameters(stranger, PADES_BASELINE_LTA, input = archived.outputBytes))
			.shouldBeRight()
			.shouldFallShort(PADES_BASELINE_T, PADES_BASELINE_LTA)
	}

	listOf(
		PADES_BASELINE_LTA to PADES_BASELINE_LT,
		PADES_BASELINE_T to PADES_BASELINE_B,
	).forEach { (asked, reached) ->
		test("a ${asked.name} request that lacks only its timestamp reports ${reached.name} and names the timestamp") {
			mockkStatic(::readCreatedSignature)
			try {
				every { readCreatedSignature(any(), any(), any()) } returns CreatedSignature("S-READ-BACK", reached)

				scene.signing(signer, scene.trusting(scene.signerCa, scene.timestampCa))
					.signDocument(scene.parameters(signer, asked))
					.shouldBeRight()
					.shouldFallShort(reached, asked) shouldContain "lacks a timestamp"
			} finally {
				unmockkStatic(::readCreatedSignature)
			}
		}
	}

	listOf(null, CreatedSignature("S-READ-BACK", null)).forEach { created ->
		listOf(PADES_BASELINE_B, PADES_BASELINE_LT).forEach { level ->
			test("a ${level.name} signature read back as $created claims no level and says that its own is not known") {
				mockkStatic(::readCreatedSignature)
				try {
					every { readCreatedSignature(any(), any(), any()) } returns created

					val result = scene.signing(signer, scene.trusting(scene.signerCa, scene.timestampCa))
						.signDocument(scene.parameters(signer, level))
						.shouldBeRight()

					result.signatureLevel shouldBe "UNKNOWN"
					result.hasRevocationWarnings.shouldBeTrue()
					result.warnings.first() shouldContain "could not be read back from the signed document"
					result.warnings.first() shouldContain "the ${level.name} asked for"
					result.warnings.filter { "asked for" in it } shouldHaveSize 1
				} finally {
					unmockkStatic(::readCreatedSignature)
				}
			}
		}
	}
})
