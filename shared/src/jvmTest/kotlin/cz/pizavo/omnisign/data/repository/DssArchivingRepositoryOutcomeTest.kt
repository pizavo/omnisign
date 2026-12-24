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
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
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
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies what [DssArchivingRepository] says of a document it extended, for documents that DSS really
 * extends, with its timestamps and revocation lists from servers on the loopback interface.
 *
 * Revocation data counts as missing only for a certificate the finished document holds none for. DSS says
 * so of every certificate of a B-B signature before it has looked for any, and of one whose own address
 * failed though the list fetched for another certificate of the same issuer covers it.
 *
 * An extension that stays below the level asked for says so first of all, and why. DSS extends every
 * signature of a document, so the lowest one counts. Signatures that have no baseline level at all, as
 * plain PKCS#7 ones do not, are judged by what the extension added to them.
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

	/** What the extension of [document] to [level] under [config] gives, with every authority in [trust] trusted. */
	suspend fun extend(
		document: ByteArray,
		level: SignatureLevel,
		config: ResolvedConfig = config(),
		trust: TrustStore? = null,
	): ArchivingResult = scene.archiving(trust ?: everyAuthority())
		.extendDocument(ArchivingParameters(document, "contract.pdf", level, config))
		.shouldBeRight()

	/** Check that this result has the [level] it was asked for, and says nothing of a shortfall. */
	fun ArchivingResult.shouldReach(level: SignatureLevel) {
		newSignatureLevel shouldBe level.name
		fallsShortOf(level).shouldBeFalse()
		levelShortfall.shouldBeNull()
	}

	/** Check that this result says, first of all, that [reached] is not the [asked] level, with the message [key]. */
	fun ArchivingResult.shouldFallShort(reached: SignatureLevel, asked: SignatureLevel, key: MessageKey) {
		newSignatureLevel shouldBe reached.name
		fallsShortOf(asked).shouldBeTrue()
		levelShortfall.shouldBeInstanceOf<LocalizableText.Keyed>().key shouldBe key
		warnings.first() shouldContain "reached level ${reached.name}, not the ${asked.name} asked for"
		warnings.first() shouldContain "or settle for ${reached.name}."
		warnings.filter { "asked for" in it } shouldHaveSize 1
	}

	/** How DSS names the certificate of [leaf]. */
	fun idOf(leaf: TestPki.Leaf): String = CertificateToken(leaf.certificate).dssIdAsString

	/** The warnings of this result that revocation data could not be retrieved. */
	fun ArchivingResult.notRetrieved() = annotatedWarnings.filter { "could not be retrieved" in it.summary.english() }

	listOf(PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { level ->
		test("a B-B document extended to ${level.name} is complete, whatever DSS said of it on the way") {
			val result = extend(signedBy(signer, secondSigner), level)

			result.achievedLevel shouldBe level
			result.shouldReach(level)
			result.revocationDataMissing.shouldBeFalse()
			result.notRetrieved().shouldBeEmpty()
			listOf(signer, secondSigner).forEach {
				result.rawWarnings shouldContain "No revocation found for the certificate ${idOf(it)}"
			}
		}

		test("a B-B document extended to ${level.name} names the one certificate of several it has no data for") {
			val result = extend(signedBy(signer, signerWithoutCrl), level)

			result.achievedLevel shouldBe PADES_BASELINE_T
			result.shouldFallShort(PADES_BASELINE_T, level, MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING)
			result.revocationDataMissing.shouldBeTrue()
			result.notRetrieved().single().affectedIds shouldBe listOf(idOf(signerWithoutCrl))
		}

		test("an extension to ${level.name} that DSS leaves at B-T says so, and names the untrusted signer") {
			val result = extend(signedBy(signer), level, trust = scene.trusting(scene.timestampCa))

			result.achievedLevel shouldBe PADES_BASELINE_T
			result.shouldFallShort(PADES_BASELINE_T, level, MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED)
			result.annotatedWarnings.first().affectedIds shouldBe listOf(idOf(signer))
		}

		test("a document of plain PKCS#7 signatures is complete once it holds what ${level.name} adds") {
			val result = extend(pdfSignedAsPkcs7(signer, scene.signerCa, scene.plainPdf()), level)

			result.achievedLevel.shouldBeNull()
			result.shouldReach(level)
			result.revocationDataMissing.shouldBeFalse()
		}

		test("a document of plain PKCS#7 signatures falls short of ${level.name} when it lacks what that level adds") {
			val document = pdfSignedAsPkcs7(signerWithoutCrl, unpublishedCa, scene.plainPdf())

			val result = extend(document, level)

			result.achievedLevel.shouldBeNull()
			result.shouldFallShort(PADES_BASELINE_T, level, MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING)
		}

		test("an extension whose level cannot be read back from the document says that it may be below ${level.name}") {
			val document = signedBy(signer)
			mockkStatic(::readPadesLevel, ::readLevelOfAdditions)
			try {
				every { readPadesLevel(any(), any(), any()) } returns null
				every { readLevelOfAdditions(any(), any(), any()) } returns null

				val result = extend(document, level)

				result.achievedLevel.shouldBeNull()
				result.fallsShortOf(level).shouldBeTrue()
				result.warnings.first() shouldContain "could not be read back from the document"
				result.warnings.first() shouldContain "the ${level.name} asked for"
			} finally {
				unmockkStatic(::readPadesLevel, ::readLevelOfAdditions)
			}
		}
	}

	test("a document with a signature at a lower level beside an extended one is lifted whole") {
		val extended = extend(signedBy(signer), PADES_BASELINE_LT).outputBytes
		val document = scene.signing(secondSigner, everyAuthority())
			.signDocument(scene.parameters(secondSigner, PADES_BASELINE_T, extended, config()))
			.shouldBeRight().outputBytes

		val result = extend(document, PADES_BASELINE_LT)

		result.achievedLevel shouldBe PADES_BASELINE_LT
		result.shouldReach(PADES_BASELINE_LT)
	}

	test("an extension with revocation checking off says that the data the level needs is missing") {
		val unchecked = config(ValidationConfig(checkRevocation = false))

		val result = extend(signedBy(signer), PADES_BASELINE_LT, unchecked)

		result.shouldFallShort(
			PADES_BASELINE_T, PADES_BASELINE_LT, MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING,
		)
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
		result.shouldReach(PADES_BASELINE_T)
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
