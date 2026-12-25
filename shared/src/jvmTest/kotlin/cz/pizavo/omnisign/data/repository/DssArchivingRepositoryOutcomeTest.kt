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
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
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
import kotlinx.coroutines.delay
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies what [DssArchivingRepository] says of a document it extended, for documents that DSS really
 * extends, with its timestamps and revocation lists from servers on the loopback interface.
 *
 * Revocation data counts as missing only for a certificate the finished document holds none for. DSS says
 * so of every certificate of a B-B signature before it has looked for any, and of one whose own address
 * failed though the list fetched for another certificate of the same issuer covers it.
 *
 * A download that failed counts as well for a certificate the document holds data for, when that data is
 * older than a signature or timestamp the certificate was used for and the extension obtained none: then
 * the failed refresh is what the user has to know of.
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
	val changingAuthority = scene.authority("OmniSign Test CA Whose CRL Changes")
	val changingCrl = "/changing.crl"
	val responderCrl = "/responder.crl"
	val ocsp = "/delegated.ocsp"
	val signerWithOcsp = scene.signer(
		"OmniSign Test Signer With OCSP", LoopbackSigning.MISSING_CRL, changingAuthority, ocsp = ocsp,
	)
	val responder = scene.signer("OmniSign Test OCSP Responder", responderCrl, changingAuthority, ocspSigning = true)

	/** A store that trusts every authority there is. */
	suspend fun everyAuthority(): TrustStore =
		scene.trusting(scene.signerCa, scene.timestampCa, unpublishedCa, changingAuthority.certificate)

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

	/** The DSS identifiers of the signers whose revocation data this result calls older than the signature. */
	fun ArchivingResult.predating(): List<String> = annotatedWarnings
		.filter { "in the signing chain predates the signature timestamp" in it.summary.english() }
		.flatMap { it.affectedIds }

	/** What DSS said of a download that failed for the certificate of [leaf]. */
	fun ArchivingResult.failedDownloads(leaf: TestPki.Leaf): List<String> =
		rawWarnings.filter { "Unable to retrieve" in it && idOf(leaf) in it }

	/**
	 * Publish the changing list anew, produced [age] ago, naming a time [validFor] after that for the next and
	 * listing the certificate of [suspended], if there is one, as on hold.
	 */
	fun publishAnew(age: Duration = 1.hours, validFor: Duration = 48.hours, suspended: TestPki.Leaf? = null) =
		scene.publish(changingCrl, changingAuthority, age, validFor, suspended)

	/** The [document] with a signature of [leaf] at B-T added. */
	suspend fun timestampedBy(leaf: TestPki.Leaf, document: ByteArray = scene.plainPdf()): ByteArray =
		scene.signing(leaf, everyAuthority())
			.signDocument(scene.parameters(leaf, PADES_BASELINE_T, document, config()))
			.shouldBeRight().outputBytes

	/** Wait until whatever is dated next bears a later second than what was dated last. */
	suspend fun nextSecond() = delay(1.1.seconds)

	/** Have the responder of [signerWithOcsp] answer that its certificate is good, as of a later second. */
	suspend fun answerOcsp() {
		nextSecond()
		scene.answerOcsp(ocsp, signerWithOcsp, changingAuthority, responder)
	}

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

		test("an extension to ${level.name} says so when it could not refresh data older than the signature") {
			val leaf = scene.signer("OmniSign Test Signer Of A Withdrawn CRL", changingCrl, changingAuthority)
			publishAnew()
			val document = extend(signedBy(leaf), PADES_BASELINE_LT).outputBytes
			scene.withdraw(changingCrl)

			val result = extend(document, level)

			result.achievedLevel shouldBe level
			result.shouldReach(level)
			result.revocationDataMissing.shouldBeTrue()
			result.notRetrieved().single().affectedIds shouldBe listOf(idOf(leaf))
			result.predating() shouldBe listOf(idOf(leaf))
		}

		listOf("another", "the same").forEach { first ->
			test("an extension to ${level.name} says so too when a signature of $first signer predates the old data") {
				val leaf = scene.signer("OmniSign Test Signer Of A Second Signature", changingCrl, changingAuthority)
				val once = if (first == "another") {
					extend(signedBy(signer), PADES_BASELINE_T).outputBytes
				} else {
					timestampedBy(leaf)
				}
				nextSecond()
				publishAnew(age = Duration.ZERO)
				nextSecond()
				val document = extend(timestampedBy(leaf, once), PADES_BASELINE_LT).outputBytes
				scene.withdraw(changingCrl)

				val result = extend(document, level)

				result.shouldReach(level)
				result.revocationDataMissing.shouldBeTrue()
				result.notRetrieved().single().affectedIds shouldBe listOf(idOf(leaf))
				result.predating() shouldNotContain idOf(leaf)
			}
		}

		test("an extension to ${level.name} reports nothing while the list of the OCSP responder can be fetched") {
			scene.publish(responderCrl, changingAuthority)
			listOf(signedBy(signerWithOcsp), timestampedBy(signerWithOcsp)).forEach { document ->
				answerOcsp()

				val first = extend(document, level)
				val again = extend(first.outputBytes, level)

				listOf(first, again).forEach { result ->
					result.shouldReach(level)
					result.failedDownloads(responder).shouldBeEmpty()
					result.revocationDataMissing.shouldBeFalse()
					result.notRetrieved().shouldBeEmpty()
				}
			}
		}

		test("an extension to ${level.name} says so when it could not fetch or refresh the OCSP responder's list") {
			scene.withdraw(responderCrl)
			val document = timestampedBy(signerWithOcsp)
			answerOcsp()

			val without = extend(document, level)
			scene.publish(responderCrl, changingAuthority)
			val first = extend(document, level)
			scene.withdraw(responderCrl)
			val again = extend(first.outputBytes, level)

			first.notRetrieved().shouldBeEmpty()
			listOf(without to listOf(responder, signerWithOcsp), again to listOf(responder)).forEach { (result, named) ->
				result.revocationDataMissing.shouldBeTrue()
				result.notRetrieved().single().affectedIds shouldContainExactlyInAnyOrder named.map(::idOf)
			}
		}

		test("an extension to ${level.name} that DSS leaves at B-T says so, and names the signer without an issuer") {
			val result = extend(signedBy(signer), level, trust = scene.trusting(scene.timestampCa))

			result.achievedLevel shouldBe PADES_BASELINE_T
			result.shouldFallShort(PADES_BASELINE_T, level, MessageKey.WARNING_LEVEL_ISSUER_MISSING)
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
				every { readPadesLevel(any(), any(), any(), any()) } returns null
				every { readLevelOfAdditions(any(), any(), any(), any()) } returns null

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

	test("a dead OCSP address does not count beside a list the same extension fetched, though that list is old") {
		val leaf = scene.signer(
			"OmniSign Test Signer With A Dead OCSP", changingCrl, changingAuthority, ocsp = LoopbackSigning.MISSING_OCSP,
		)
		publishAnew(age = 2.hours)

		val first = extend(signedBy(leaf), PADES_BASELINE_LT)
		publishAnew(age = 1.hours)
		val refreshed = extend(first.outputBytes, PADES_BASELINE_LT)

		listOf(first, refreshed).forEach { result ->
			result.failedDownloads(leaf).single() shouldContain "Unable to retrieve OCSP response"
			result.predating() shouldBe listOf(idOf(leaf))
			result.revocationDataMissing.shouldBeFalse()
			result.notRetrieved().shouldBeEmpty()
		}
	}

	test("a failed download beside old data is reported when the document as it was cannot be judged") {
		val leaf = scene.signer(
			"OmniSign Test Signer Of A Lost Input", changingCrl, changingAuthority, ocsp = LoopbackSigning.MISSING_OCSP,
		)
		publishAnew()
		val document = signedBy(leaf)
		val parameters = mockk<ArchivingParameters> {
			every { inputBytes } returnsMany List(7) { document } + "no PDF".encodeToByteArray()
			every { inputName } returns "contract.pdf"
			every { targetLevel } returns PADES_BASELINE_LT
			every { lostSignatures } returns emptySet()
			every { stopsForMissingData } returns false
			every { resolvedConfig } returns config()
		}

		val result = scene.archiving(everyAuthority()).extendDocument(parameters).shouldBeRight()

		result.shouldReach(PADES_BASELINE_LT)
		result.revocationDataMissing.shouldBeTrue()
		result.notRetrieved().single().affectedIds shouldBe listOf(idOf(leaf))
	}

	test("what an extension fetched for one signer does not hide that it could not refresh another's old data") {
		val leaf = scene.signer("OmniSign Test Signer Before Another", changingCrl, changingAuthority)
		publishAnew()
		val extended = extend(signedBy(leaf), PADES_BASELINE_LT).outputBytes
		scene.withdraw(changingCrl)
		val document = timestampedBy(signer, extended)

		val result = extend(document, PADES_BASELINE_LT)

		result.shouldReach(PADES_BASELINE_LT)
		result.revocationDataMissing.shouldBeTrue()
		result.notRetrieved().single().affectedIds shouldBe listOf(idOf(leaf))
	}

	test("a download that failed for a certificate whose data in the document is newer than the signature is no loss") {
		val leaf = scene.signer("OmniSign Test Signer Of An Expired CRL", changingCrl, changingAuthority)
		val document = timestampedBy(leaf)
		nextSecond()
		publishAnew(age = Duration.ZERO, validFor = 1.seconds)
		val extended = extend(document, PADES_BASELINE_LT).outputBytes
		nextSecond()
		scene.withdraw(changingCrl)

		val result = extend(extended, PADES_BASELINE_LT)

		result.failedDownloads(leaf) shouldHaveSize 1
		result.shouldReach(PADES_BASELINE_LT)
		result.revocationDataMissing.shouldBeFalse()
		result.notRetrieved().shouldBeEmpty()
		result.predating().shouldBeEmpty()
	}

	test("the archive timestamp an extension adds makes no data old that is newer than all there was before") {
		val leaf = scene.signer(
			"OmniSign Test Signer Of The Timestamp CA", LoopbackSigning.TIMESTAMP_CRL, scene.timestampAuthority,
		)
		val document = timestampedBy(leaf)
		nextSecond()
		try {
			scene.publish(
				LoopbackSigning.TIMESTAMP_CRL, scene.timestampAuthority, age = Duration.ZERO, validFor = 1.seconds,
			)
			val extended = extend(document, PADES_BASELINE_LT).outputBytes
			nextSecond()
			scene.withdraw(LoopbackSigning.TIMESTAMP_CRL)

			val result = extend(extended, PADES_BASELINE_LTA)

			listOf(leaf, scene.timestampServer).forEach { result.failedDownloads(it) shouldHaveSize 1 }
			result.shouldReach(PADES_BASELINE_LTA)
			result.revocationDataMissing.shouldBeFalse()
			result.notRetrieved().shouldBeEmpty()
		} finally {
			scene.publish(LoopbackSigning.TIMESTAMP_CRL, scene.timestampAuthority)
		}
	}

	test("a refresh that failed for the certificate of the timestamp server counts as well") {
		val document = extend(signedBy(signer), PADES_BASELINE_LT).outputBytes
		scene.withdraw(LoopbackSigning.TIMESTAMP_CRL)
		try {
			val result = extend(document, PADES_BASELINE_LT)

			result.shouldReach(PADES_BASELINE_LT)
			result.revocationDataMissing.shouldBeTrue()
			result.notRetrieved().single().affectedIds shouldBe listOf(idOf(scene.timestampServer))
		} finally {
			scene.publish(LoopbackSigning.TIMESTAMP_CRL, scene.timestampAuthority)
		}
	}

	test("a list that only suspends a certificate covers nothing, so a failed download beside it counts") {
		val leaf = scene.signer("OmniSign Suspended Test Signer", changingCrl, changingAuthority)
		val document = timestampedBy(leaf)
		nextSecond()
		publishAnew(age = Duration.ZERO, suspended = leaf)
		val extended = extend(document, PADES_BASELINE_LT).outputBytes
		scene.withdraw(changingCrl)

		val result = extend(extended, PADES_BASELINE_LT)

		result.shouldReach(PADES_BASELINE_LT)
		result.revocationDataMissing.shouldBeTrue()
		result.notRetrieved().single().affectedIds shouldBe listOf(idOf(leaf))
	}

	test("a list newer than the first timestamp over an OCSP responder's certificate is not old") {
		val document = timestampedBy(signerWithOcsp)
		answerOcsp()
		scene.publish(responderCrl, changingAuthority)
		val sealed = extend(document, PADES_BASELINE_LTA).outputBytes
		nextSecond()
		scene.publish(responderCrl, changingAuthority, age = Duration.ZERO, validFor = 1.seconds)
		repeat(2) { nextSecond() }
		val refreshed = extend(sealed, PADES_BASELINE_LTA).outputBytes
		scene.withdraw(responderCrl)

		val result = extend(refreshed, PADES_BASELINE_LTA)

		result.failedDownloads(responder) shouldHaveSize 1
		result.revocationDataMissing.shouldBeFalse()
		result.notRetrieved().shouldBeEmpty()
	}

	test("a list issued after a certificate expired does not hide that an old one could not be refreshed") {
		val expired =
			scene.signer("OmniSign Expired Signer With A CRL", changingCrl, changingAuthority, validForDays = -1)
		val neighbour = scene.signer("OmniSign Neighbour Of An Expired Signer", changingCrl, changingAuthority)
		val lenient = config(ValidationConfig(allowExpiredCertificate = true))
		publishAnew(age = 48.hours, validFor = 480.hours)
		val document =
			extend(signedBy(expired, neighbour, config = lenient), PADES_BASELINE_LT, lenient).outputBytes
		nextSecond()
		publishAnew(age = Duration.ZERO)
		val refreshed = extend(document, PADES_BASELINE_LT, lenient).outputBytes
		scene.withdraw(changingCrl)

		val result = extend(refreshed, PADES_BASELINE_LT, lenient)

		result.revocationDataMissing.shouldBeTrue()
		result.notRetrieved().single().affectedIds shouldBe listOf(idOf(expired))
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
