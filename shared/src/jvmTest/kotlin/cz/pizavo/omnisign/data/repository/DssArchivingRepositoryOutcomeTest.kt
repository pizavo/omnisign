package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.FileRenewalLock
import cz.pizavo.omnisign.data.service.FileRenewalRunRecordStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.CheckArchivalRenewalUseCase
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.model.x509.CertificateToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies what [DssArchivingRepository] says of a document it extended, for documents that DSS really
 * extends, with its timestamps and revocation lists from servers on the loopback interface.
 *
 * Revocation data counts as missing only for a certificate the finished document holds none for. DSS says
 * so of every certificate of a B-B signature before it has looked for any, and of one whose own address
 * failed though the list fetched for another certificate of the same issuer covers it.
 */
class DssArchivingRepositoryOutcomeTest : FunSpec({

	timeout = 2.minutes.inWholeMilliseconds

	val scene = LoopbackSigning(tempdir())
	afterSpec { scene.close() }

	val signer = scene.signer("OmniSign Test Signer")
	val secondSigner = scene.signer("OmniSign Second Test Signer")
	val signerWithoutCrl = scene.signer(
		"OmniSign Test Signer Without A CRL", LoopbackSigning.MISSING_CRL, scene.unpublishedAuthority,
	)
	val unpublishedCa = scene.unpublishedAuthority.certificate

	/** A store that trusts every authority there is. */
	suspend fun everyAuthority(): TrustStore = scene.trusting(scene.signerCa, scene.timestampCa, unpublishedCa)

	/** The configuration that extends and signs under [validation], with its timestamps from the loopback server. */
	fun config(validation: ValidationConfig = ValidationConfig()): ResolvedConfig =
		ResolvedConfig.resolve(scene.global(validation = validation), null, null).shouldBeRight()

	/** A document that each of [signers] has signed at B-B under [config], in that order. */
	suspend fun signedBy(vararg signers: TestPki.Leaf, config: ResolvedConfig = config()): ByteArray =
		signers.fold(scene.plainPdf()) { document, leaf ->
			scene.signing(leaf, everyAuthority())
				.signDocument(scene.parameters(leaf, PADES_BASELINE_B, document, config))
				.shouldBeRight().outputBytes
		}

	/** What the extension of [document] to [level] under [config] gives, with every authority trusted. */
	suspend fun extend(
		document: ByteArray,
		level: SignatureLevel,
		config: ResolvedConfig = config(),
	): ArchivingResult = scene.archiving(everyAuthority())
		.extendDocument(ArchivingParameters(document, "contract.pdf", level, config))
		.shouldBeRight()

	/** How DSS names the certificate of [leaf]. */
	fun idOf(leaf: TestPki.Leaf): String = CertificateToken(leaf.certificate).dssIdAsString

	/** The warnings of this result that revocation data could not be retrieved. */
	fun ArchivingResult.notRetrieved() = annotatedWarnings.filter { "could not be retrieved" in it.summary.english() }

	listOf(PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { level ->
		test("a B-B document extended to ${level.name} is complete, whatever DSS said of it on the way") {
			val result = extend(signedBy(signer, secondSigner), level)

			result.achievedLevel shouldBe level
			result.revocationDataMissing.shouldBeFalse()
			result.notRetrieved().shouldBeEmpty()
			listOf(signer, secondSigner).forEach {
				result.rawWarnings shouldContain "No revocation found for the certificate ${idOf(it)}"
			}
		}

		test("a B-B document extended to ${level.name} names the one certificate of several it has no data for") {
			val result = extend(signedBy(signer, signerWithoutCrl), level)

			result.achievedLevel shouldBe PADES_BASELINE_T
			result.revocationDataMissing.shouldBeTrue()
			result.notRetrieved().single().affectedIds shouldBe listOf(idOf(signerWithoutCrl))
		}
	}

	test("a signature of no baseline level that lacks revocation data counts, though the level is reached") {
		val document = pdfSignedAsPkcs7(signerWithoutCrl, unpublishedCa, signedBy(signer))

		val result = extend(document, PADES_BASELINE_LT)

		result.achievedLevel shouldBe PADES_BASELINE_LT
		result.revocationDataMissing.shouldBeTrue()
		result.notRetrieved().single().affectedIds shouldBe listOf(idOf(signerWithoutCrl))
	}

	test("a certificate whose own address failed is covered by the list fetched for another of its issuer") {
		val neighbour = scene.signer("OmniSign Test Signer Beside Another", LoopbackSigning.MISSING_CRL)

		val result = extend(signedBy(neighbour, signer), PADES_BASELINE_LT)

		result.achievedLevel shouldBe PADES_BASELINE_LT
		result.revocationDataMissing.shouldBeFalse()
		result.notRetrieved().shouldBeEmpty()
	}

	test("a list issued after a certificate expired is no data for it, though the document holds that list") {
		val expired = scene.signer("OmniSign Expired Test Signer", validForDays = -1)
		val lenient = config(ValidationConfig(allowExpiredCertificate = true))

		val result = extend(signedBy(expired, signer, config = lenient), PADES_BASELINE_LT, lenient)

		result.revocationDataMissing.shouldBeTrue()
		result.notRetrieved().single().affectedIds shouldBe listOf(idOf(expired))
		result.annotatedWarnings.single { "after the certificate expired" in it.summary.english() }.affectedIds shouldBe
			listOf(idOf(expired))
	}

	test("an extension to B-T says nothing of revocation data, which it needs none of and looks for none") {
		val result = extend(signedBy(signer), PADES_BASELINE_T)

		result.achievedLevel shouldBe PADES_BASELINE_T
		result.revocationDataMissing.shouldBeFalse()
		result.annotatedWarnings.shouldBeEmpty()
		result.rawWarnings shouldContain "No revocation found for the certificate ${idOf(signer)}"
	}

	test("a renewal run seals a B-B document and writes it back") {
		val directory = tempdir()
		val file = File(directory, "contract.pdf").apply { writeBytes(signedBy(signer)) }
		val job = RenewalJob("archive", listOf(literalRenewalGlob(file.absolutePath)))
		val configuration = mockk<ConfigRepository>()
		coEvery { configuration.getCurrentConfig() } returns
			AppConfig(global = scene.global(), renewalJobs = mapOf(job.name to job))
		coEvery { configuration.loadConfig() } answers {
			AppConfig(global = scene.global(), renewalJobs = mapOf(job.name to job)).right()
		}
		val repository = scene.archiving(everyAuthority(), configuration = configuration)
		val run = RenewBatchUseCase(
			CheckArchivalRenewalUseCase(repository), ExtendDocumentUseCase(repository), configuration,
			FileRenewalLock(File(directory, "renewal.lock").toPath()),
			FileRenewalRunRecordStore(File(directory, "renewal-run.json").toPath()),
		)

		val outcome = run().shouldNotBeNull()

		outcome.errors shouldBe 0
		outcome.renewed shouldBe 1
		repository.getDocumentTimestampInfo(file.readBytes()).shouldBeRight().level shouldBe PADES_BASELINE_LTA
	}
})
