package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.LostSignature
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.bouncycastle.cert.ocsp.CertificateStatus
import org.bouncycastle.cms.CMSSignedData
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Date
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies what signing, extending and renewing make of a document that holds a signature that does not verify any
 * more, or one whose certificate expired before a timestamp covered it.
 *
 * DSS covers every signature of a document or none, and stops at the first that is broken, once the key was used and a
 * timestamp spent. A broken signature gains nothing by the operation, but it must not cost the others theirs. Neither
 * must one that nobody can verify, as its signing certificate is missing. The signature an operation makes itself still
 * has to pass every check.
 */
class BrokenSignatureTest : FunSpec({

	timeout = 3.minutes.inWholeMilliseconds

	val scene = autoClose(LoopbackSigning(tempdir()))
	val first = scene.signer("A First")
	val second = scene.signer("B Second")

	/** A signer whose certificate has expired, but not before the CRLs were issued. */
	val expired = scene.signer("A Expired", validTo = Date((scene.crlsIssued + 30.minutes).toEpochMilliseconds()))

	/** A signer for whose certificate no revocation data can be had. */
	val unanswered =
		scene.signer("A Unanswered", LoopbackSigning.MISSING_CRL, scene.unpublishedAuthority)

	val config = ResolvedConfig.resolve(scene.global(), null, null).shouldBeRight()

	/** [config] with which an expired certificate signs too. */
	val lenient = ResolvedConfig
		.resolve(scene.global(validation = ValidationConfig(allowExpiredCertificate = true)), null, null)
		.shouldBeRight()

	/** An authority of timestamps beside that of the timestamp server of [scene], which every store trusts too. */
	val otherAuthority = scene.authority("OmniSign Other Timestamp CA")

	/** [config] with a timestamp server whose certificate ends within the renewal buffer, so its seals are due. */
	val withShortServer = ResolvedConfig.resolve(
		scene.global()
			.copy(timestampServer = TimestampServerConfig(url = scene.tsaOf(otherAuthority, "/short.crl", 30).url)),
		null, null,
	).shouldBeRight()

	/** A store that trusts every authority of the signers, and those of the timestamp servers for timestamps. */
	suspend fun authorities(): TrustStore =
		scene.trusting(scene.signerCa, scene.unpublishedAuthority.certificate).also { store ->
			listOf(scene.timestampCa, otherAuthority.certificate).forEach {
				store.add(TrustScope.Global, it.encoded, TrustedCertificateType.TSA).shouldBeRight()
			}
		}

	/** What [signer] signing [document] at [level] gives under the configuration [under]. */
	suspend fun trySigning(
		document: ByteArray,
		signer: TestPki.Leaf,
		level: SignatureLevel,
		under: ResolvedConfig = config,
	): OperationResult<SigningResult> =
		scene.signing(signer, authorities()).signDocument(scene.parameters(signer, level, document, under))

	/** This document once [signer] has signed it at [level] under the configuration [under]. */
	suspend fun ByteArray.signedBy(
		signer: TestPki.Leaf,
		level: SignatureLevel = PADES_BASELINE_B,
		under: ResolvedConfig = config,
	): ByteArray = trySigning(this, signer, level, under).shouldBeRight().outputBytes

	/** What the extension of [document] to [level] gives under the configuration [under]. */
	suspend fun extend(
		document: ByteArray,
		level: SignatureLevel,
		under: ResolvedConfig = config,
	): OperationResult<ArchivingResult> =
		scene.archiving(authorities()).extendDocument(ArchivingParameters(document, "contract.pdf", level, under))

	/** This document, which has one signature, with another CMS container that [change] makes of the one it has. */
	fun ByteArray.withContainer(change: (CMSSignedData) -> ByteArray): ByteArray {
		val text = toString(Charsets.ISO_8859_1)
		val hex = Regex("/Contents ?<([0-9A-Fa-f]+)>").findAll(text).last().groupValues[1]
		val changed = change(CMSSignedData(hex.hexToByteArray().inputStream()))
		return text.replace(hex, changed.toHexString().padEnd(hex.length, '0')).toByteArray(Charsets.ISO_8859_1)
	}

	/** This document with a change to a comment of the PDF, which the signature covers and no reader looks at. */
	fun ByteArray.changed(): ByteArray = copyOf().also { bytes ->
		val comment = bytes.indexOfFirst { it == '\n'.code.toByte() } + 2
		bytes[comment] = (bytes[comment] + 1).toByte()
	}

	/** This document with a change to the value of its signature. */
	fun ByteArray.withChangedSignature(): ByteArray = withContainer { container ->
		val value = container.signerInfos.single().signature
		val hex = container.encoded.toHexString()
		val last = value.toHexString()
		hex.replace(last, last.dropLast(2) + if (last.endsWith("00")) "01" else "00").hexToByteArray()
	}

	val unverifiable = LocalizableText.of(MessageKey.WARNING_SIGNATURE_UNVERIFIABLE)

	/** A document that [signer] signed, that was changed since. */
	suspend fun changedSince(signer: TestPki.Leaf = first): ByteArray =
		scene.plainPdf().signedBy(signer, under = lenient).changed()

	/** Documents with one signature each, by [first], which is broken in the way that is said of it. */
	val damaged = mapOf<String, suspend () -> ByteArray>(
		"covers what was changed" to { changedSince() },
		"was changed itself" to { scene.plainPdf().signedBy(first).withChangedSignature() },
		"is broken and no PAdES one" to { pdfSignedAsPkcs7(first, scene.signerCa, scene.plainPdf()).changed() },
	)

	/** This document, which has no validation data, with an update that adds some, with [content] as its one [entry]. */
	fun ByteArray.withValidationData(entry: String, content: ByteArray): ByteArray = Loader.loadPDF(this).use { pdf ->
		val stream = pdf.document.createCOSStream()
		stream.createOutputStream().use { it.write(content) }
		val data = COSDictionary().apply { setItem(COSName.getPDFName(entry), COSArray().apply { add(stream) }) }
		val catalog = pdf.documentCatalog.cosObject.apply { setItem(COSName.getPDFName("DSS"), data) }
		listOf(stream, data, catalog).forEach { it.isNeedToBeUpdated = true }
		ByteArrayOutputStream().also { pdf.saveIncremental(it) }.toByteArray()
	}

	/** What validation says of each signature of [document]. */
	suspend fun validated(document: ByteArray): List<SignatureValidationResult> =
		DssValidationRepository(scene.factory, authorities(), DssWarningSanitizer(), DocumentInputErrorDetector())
			.validateDocument(ValidationParameters(document, "contract.pdf", resolvedConfig = config))
			.shouldBeRight().signatures

	/** What validation says of each signature of [document], by the name of its signer. */
	suspend fun verdicts(document: ByteArray): Map<String, SignatureValidationResult> =
		validated(document).associateBy { it.signedBy }

	/** What an operation says itself in these warnings, without the lines of DSS that it hands on as they are. */
	fun List<AnnotatedWarning>.told(): List<LocalizableText.Keyed> =
		map { it.summary }.filterIsInstance<LocalizableText.Keyed>()

	/** Check that the signature of [signer] in [document] validates at [level]. */
	suspend fun checkValid(document: ByteArray, signer: String, level: SignatureLevel) {
		val verdict = verdicts(document).getValue(signer)

		withClue(verdict.errors) { verdict.indication shouldBe ValidationIndication.TOTAL_PASSED }
		verdict.signatureLevel shouldBe level.name.replace("PADES_", "PAdES_").replace('_', '-')
	}

	/** The signers that DSS names in [document] without anything that OmniSign adds to it. */
	fun signersToDss(document: ByteArray): List<String?> = PDFDocumentValidator(InMemoryDocument(document))
		.apply { setCertificateVerifier(CommonCertificateVerifier()) }
		.validateDocument().simpleReport.let { report -> report.signatureIdList.map { report.getSignedBy(it) } }

	/** The signers that these warnings say are broken. */
	fun List<AnnotatedWarning>.brokenSigners(): List<String> =
		told().filter { it.key == MessageKey.WARNING_SIGNATURE_BROKEN }.map { it.args.single() }

	/** What was spent while [operation] ran: how many timestamps were asked for and how often a token was opened. */
	suspend fun spentIn(operation: suspend () -> Unit): Pair<Int, Int> {
		val timestamps = scene.tsa.requestedDigests.size
		val opened = scene.tokensOpened.get()
		operation()
		return scene.tsa.requestedDigests.size - timestamps to scene.tokensOpened.get() - opened
	}

	/** A file that holds [document]. */
	fun fileWith(document: ByteArray): File = File(tempdir(), "contract.pdf").apply { writeBytes(document) }

	/** What the renewal check finds that [document] needs, without the identifiers DSS gives its signatures. */
	suspend fun assess(document: ByteArray, under: ResolvedConfig = config): RenewalAssessment =
		scene.archiving(authorities())
			.needsArchivalRenewal(fileWith(document).absolutePath, resolvedConfig = under).shouldBeRight()
			.copy(signaturesBelowLt = emptySet())

	/** The renewal of the document in [file]. */
	suspend fun renewalOf(file: File): RenewBatchUseCase {
		val trust = authorities()
		return scene.renewing(file) { scene.archiving(trust, configuration = it) }
	}

	damaged.forEach { (name, documentWithIt) ->
		listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { level ->
			test("a signature that $name does not keep another from ${level.name}") {
				val result = extend(documentWithIt().signedBy(second), level).shouldBeRight()

				result.achievedLevel shouldBe level
				result.revocationDataMissing.shouldBeFalse()
				result.fallsShortOf(level).shouldBeFalse()
				result.annotatedWarnings.brokenSigners() shouldBe listOf("A First")
				checkValid(result.outputBytes, "B Second", level)
				verdicts(result.outputBytes).getValue("A First").indication shouldBe ValidationIndication.TOTAL_FAILED
			}
		}

		test("signing goes on after a signature that $name, at every level, and names its signer") {
			SignatureLevel.entries.forAll { level ->
				val result = trySigning(documentWithIt(), second, level).shouldBeRight()

				result.signatureLevel shouldBe level.name
				result.annotatedWarnings.brokenSigners() shouldBe listOf("A First")
				checkValid(result.outputBytes, "B Second", level)
			}
		}
	}

	SignatureLevel.entries.forEach { made ->
		test("signatures without a certificate cost one at ${made.name} no extension, and one warning tells of them") {
			val document = scene.plainPdf().signedBy(first).withoutCertificates().signedBy(first).withoutCertificates()
				.signedBy(second, made)
			val alone = scene.plainPdf().signedBy(second, made)

			listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).filter { it >= made }.forAll { level ->
				val result = extend(document, level).shouldBeRight()
				val expected = extend(alone, level).shouldBeRight()

				result.achievedLevel shouldBe expected.achievedLevel
				result.revocationDataMissing shouldBe expected.revocationDataMissing
				result.annotatedWarnings.told().filter { it.isAboutBrokenSignature() } shouldBe listOf(unverifiable)
				checkValid(result.outputBytes, "B Second", expected.achievedLevel.shouldNotBeNull())
				verdicts(result.outputBytes).filterValues { it.indication == ValidationIndication.TOTAL_PASSED }.keys
					.shouldContainExactly("B Second")
				if (level == PADES_BASELINE_LTA) signersToDss(result.outputBytes) shouldContain "B Second"
			}
			assess(document).let { it.copy(lostSignatures = emptyList()) } shouldBe assess(alone)
		}
	}

	test("signing goes on after a signature without a certificate, at every level, and says that it has none") {
		val document = scene.plainPdf().signedBy(first).withoutCertificates()
		SignatureLevel.entries.forAll { level ->
			val result = trySigning(document, second, level).shouldBeRight()

			result.signatureLevel shouldBe level.name
			result.annotatedWarnings.told().filter { it.isAboutBrokenSignature() } shouldBe listOf(unverifiable)
			checkValid(result.outputBytes, "B Second", level)
			val alone = scene.plainPdf().signedBy(second, level)
			SignatureLevel.entries.forAll { next ->
				trySigning(result.outputBytes, first, next).shouldBeRight().signatureLevel shouldBe
					trySigning(alone, first, next).shouldBeRight().signatureLevel
			}
		}
	}

	test("signing speaks of a signature without a certificate unless the finished document has the certificate") {
		listOf(second to PADES_BASELINE_LT, unanswered to null).forAll { (signer, foundFrom) ->
			val document = changedSince().signedBy(signer).withoutCertificates().signedBy(second)

			SignatureLevel.entries.forAll { level ->
				val isFound = foundFrom != null && level >= foundFrom
				val result = trySigning(document, second, level).shouldBeRight()
				val told = result.annotatedWarnings.told()

				result.signatureLevel shouldBe level.name
				result.annotatedWarnings.brokenSigners() shouldBe listOf("A First")
				told.count { it == unverifiable } shouldBe if (isFound) 0 else 1
				validated(result.outputBytes).filter { it.indication == ValidationIndication.TOTAL_PASSED }
					.map { it.signedBy } shouldBe List(if (isFound) 3 else 2) { "B Second" }
			}
		}
	}

	test("a signature without a certificate costs nothing beside validation data that no timestamp covers either") {
		val issuer = scene.unpublishedAuthority
		val issued = Date(scene.crlsIssued.toEpochMilliseconds())
		val until = issuer.certificate.notAfter
		val authority = TestPki(issuer.certificate, issuer.privateKey)
		val crl = authority.buildCrl(issued, until).encoded
		val ocsp = authority
			.buildOcspResponse(unanswered.certificate, CertificateStatus.GOOD, issued, until, issuer)
		val bare = scene.plainPdf().signedBy(first).withoutCertificates()
		val document = bare.withValidationData("CRLs", crl)

		listOf(document, bare.withValidationData("OCSPs", ocsp)).forAll {
			readHeldSignatures(it, CommonCertificateVerifier(), scene.factory.buildPdfObjectFactory())
				.map { held -> held.hasCertificate to held.isBroken } shouldBe listOf(false to true)
		}
		SignatureLevel.entries.forAll { level ->
			val signed = trySigning(document, second, level).shouldBeRight()

			signed.signatureLevel shouldBe level.name
			signed.annotatedWarnings.told().filter { it.isAboutBrokenSignature() } shouldBe listOf(unverifiable)
			checkValid(signed.outputBytes, "B Second", level)
		}
		listOf(
			document.signedBy(second),
			document.signedBy(second, PADES_BASELINE_T),
			bare.signedBy(second, PADES_BASELINE_T).withValidationData("CRLs", crl),
		).forAll { signedTwice ->
			listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forAll { level ->
				val extended = extend(signedTwice, level).shouldBeRight()

				extended.achievedLevel shouldBe level
				extended.annotatedWarnings.told().filter { it.isAboutBrokenSignature() } shouldBe listOf(unverifiable)
				checkValid(extended.outputBytes, "B Second", level)
			}
			val file = fileWith(signedTwice)
			renewalOf(file)().shouldNotBeNull().let { listOf(it.renewed, it.errors, it.unrecoverable) } shouldBe
				listOf(1, 0, 0)
			checkValid(file.readBytes(), "B Second", PADES_BASELINE_LTA)
		}
	}

	test("a signature whose certificate only the validation data has is no broken one") {
		val whole = scene.plainPdf().signedBy(first)
		val document = whole.withoutCertificates().withValidationData("Certs", first.certificate.encoded)
		val file = fileWith(document)

		readHeldSignatures(document, CommonCertificateVerifier(), scene.factory.buildPdfObjectFactory())
			.map { Triple(it.signer, it.hasCertificate, it.isBroken) } shouldBe listOf(Triple("A First", true, false))
		listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forAll { level ->
			val extended = extend(document, level).shouldBeRight()
			val signed = trySigning(document, second, level).shouldBeRight()

			extended.newSignatureLevel shouldBe level.name
			signed.signatureLevel shouldBe level.name
			(extended.annotatedWarnings + signed.annotatedWarnings).told().filter { it.isAboutBrokenSignature() }
				.shouldBeEmpty()
			verdicts(extended.outputBytes).getValue("A First").indication shouldBe ValidationIndication.TOTAL_PASSED
		}
		assess(document) shouldBe assess(whole)
		renewalOf(file)().shouldNotBeNull().let { listOf(it.renewed, it.errors, it.unrecoverable) } shouldBe
			listOf(1, 0, 0)
		verdicts(file.readBytes()).getValue("A First").indication shouldBe ValidationIndication.TOTAL_PASSED
	}

	test("a warning names each signer of a broken signature once, and none of a sound one") {
		val twice = scene.plainPdf().signedBy(first).signedBy(first).signedBy(expired, under = lenient).changed()
		SignatureLevel.entries.forAll { level ->
			trySigning(twice.signedBy(second), second, level).shouldBeRight()
				.annotatedWarnings.brokenSigners() shouldBe listOf("A First", "A Expired")
			trySigning(scene.plainPdf().signedBy(first), second, level).shouldBeRight()
				.annotatedWarnings.brokenSigners().shouldBeEmpty()
		}
	}

	test("the earlier signatures take a reading of their own only where signing covers them too") {
		val document = changedSince()
		listOf(PADES_BASELINE_B to 0, PADES_BASELINE_T to 0, PADES_BASELINE_LT to 1, PADES_BASELINE_LTA to 1)
			.forAll { (level, readings) ->
				mockkStatic(::readHeldSignatures)
				try {
					listOf(document, scene.plainPdf()).forEach { trySigning(it, second, level).shouldBeRight() }

					verify(exactly = readings) { readHeldSignatures(any(), any(), any()) }
				} finally {
					unmockkStatic(::readHeldSignatures)
				}
			}
	}

	test("the signatures a document holds are read with the PDF object factory given, and none from what is no PDF") {
		val factory = spyk(scene.factory.buildPdfObjectFactory())
		val verifier = CommonCertificateVerifier()

		readHeldSignatures(changedSince(), verifier, factory).single().isBroken.shouldBeTrue()

		verify(atLeast = 1) { factory.newPAdESSignatureService() }
		readHeldSignatures("no PDF".encodeToByteArray(), verifier, factory).shouldBeEmpty()
	}

	test("a broken signature is named although the finished document cannot be read back") {
		val document = changedSince()
		mockkStatic(::readCreatedSignature)
		try {
			every { readCreatedSignature(any(), any(), any()) } returns null

			trySigning(document, second, PADES_BASELINE_LT).shouldBeRight()
				.annotatedWarnings.brokenSigners() shouldBe listOf("A First")
		} finally {
			unmockkStatic(::readCreatedSignature)
		}
	}

	test("an earlier signature with a digest algorithm nobody knows hides nothing of the new one") {
		val unknown = scene.plainPdf().signedBy(first).withContainer {
			it.encoded.toHexString().replace("608648016503040201", "60864801650304027f").hexToByteArray()
		}
		listOf(PADES_BASELINE_B, PADES_BASELINE_T).forAll { level ->
			trySigning(unknown, second, level).shouldBeRight().signatureLevel shouldBe level.name
		}
	}

	test("what cannot be had for a broken signature does not count for the others") {
		val broken = scene.plainPdf().signedBy(unanswered).changed()
		val alone = extend(scene.plainPdf().signedBy(second), PADES_BASELINE_LTA).shouldBeRight()

		val extended = extend(broken.signedBy(second), PADES_BASELINE_LTA).shouldBeRight()

		extended.achievedLevel shouldBe PADES_BASELINE_LTA
		extended.revocationDataMissing.shouldBeFalse()
		extended.annotatedWarnings.told() shouldBe
			alone.annotatedWarnings.told() + LocalizableText.of(MessageKey.WARNING_SIGNATURE_BROKEN, "A Unanswered")
		extended.annotatedWarnings.map { it.summary.english() }.filter { "candidates list" in it }.shouldBeEmpty()
		checkValid(extended.outputBytes, "B Second", PADES_BASELINE_LTA)
	}

	test("what cannot be had for a signer counts when one of two signatures of the signer verifies") {
		val document = scene.plainPdf().signedBy(unanswered).changed().signedBy(unanswered)

		val result = extend(document, PADES_BASELINE_LT).shouldBeRight()

		result.revocationDataMissing.shouldBeTrue()
		result.achievedLevel shouldBe PADES_BASELINE_T
	}

	test("a broken signature is passed over although its certificate has expired without a timestamp") {
		val document = changedSince(expired).signedBy(second)
		extend(document, PADES_BASELINE_LTA).shouldBeRight().achievedLevel shouldBe PADES_BASELINE_LTA

		val signed = trySigning(changedSince(expired), second, PADES_BASELINE_LTA).shouldBeRight()

		signed.signatureLevel shouldBe PADES_BASELINE_LTA.name
		signed.annotatedWarnings.brokenSigners() shouldBe listOf("A Expired")
	}

	test("a document without any signature that verifies is not extended, and nothing is spent on it") {
		val one = changedSince()
		val both = scene.plainPdf().signedBy(first).signedBy(second).changed()
		listOf(one to "A First", both to "A First, B Second").forAll { (document, signers) ->
			listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forAll { level ->
				spentIn {
					val error = extend(document, level).shouldBeLeft()

					error.shouldBeInstanceOf<ArchivingError.SignaturesBroken>()
					error.message shouldContain "none of its signatures verifies"
					error.details shouldBe signers
				} shouldBe (0 to 0)
			}
		}
	}

	test("a document whose only signature has no certificate is left alone, and a renewal says so once") {
		val document = scene.plainPdf().signedBy(first).withoutCertificates()
		val file = fileWith(document)
		val run = renewalOf(file)

		spentIn {
			listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forAll { level ->
				val error = extend(document, level).shouldBeLeft()

				error.shouldBeInstanceOf<ArchivingError.SignaturesBroken>()
				error.message shouldContain "or their signing certificates are missing"
			}
			val results = List(2) { run().shouldNotBeNull() }

			results.forAll { listOf(it.renewed, it.errors, it.unrecoverable) shouldBe listOf(0, 0, 1) }
			results.map { it.jobs.single().newlyUnrecoverable } shouldBe listOf(1, 0)
			results.first().jobs.single().files.single().message.shouldNotBeNull() shouldContain
				"or their signing certificates are missing"
		} shouldBe (0 to 0)
		file.readBytes() shouldBe document
	}

	test("the refusal names the signers without the control characters in their names") {
		val document = changedSince(scene.signer("A \u001B[2K First"))

		extend(document, PADES_BASELINE_LTA).shouldBeLeft().details shouldBe "A \\u001b[2K First"
	}

	test("a broken signature below the level asked for is no reason to extend a document") {
		val archived = scene.plainPdf().signedBy(second, PADES_BASELINE_LTA)
		val document = archived.signedBy(first).withChangedSignature()

		extend(document, PADES_BASELINE_T).shouldBeLeft() shouldBe ArchivingError.signaturesAboveTarget()
	}

	test("the signature that is made has to pass every check beside a broken one") {
		listOf(changedSince(), scene.plainPdf().signedBy(first).withoutCertificates()).forAll { document ->
			val refused = trySigning(document, expired, PADES_BASELINE_LTA).shouldBeLeft()

			refused.shouldBeInstanceOf<SigningError.ExpiredCertificate>()
			refused.message shouldContain "A Expired"
		}
	}

	test("an earlier signature that no timestamp proves in time stops B-LT and B-LTA before the PIN") {
		val document = scene.plainPdf().signedBy(expired, under = lenient)
		val day = scene.crlsIssued.plus(30.minutes).toString().substringBefore('T')
		listOf(PADES_BASELINE_LT, PADES_BASELINE_LTA).forAll { level ->
			spentIn {
				trySigning(document, second, level).shouldBeLeft() shouldBe
					SigningError.earlierCertificateExpired("A Expired", day)
			} shouldBe (0 to 0)
		}
		val told = SigningError.earlierCertificateExpired("A Expired", day).message
		listOf("A Expired", day, "Sign at B-B or B-T instead", "allow signing with an expired certificate")
			.forAll { told shouldContain it }
	}

	test("what the refusal of B-LT names as the way out works") {
		val document = scene.plainPdf().signedBy(expired, under = lenient)
		listOf(PADES_BASELINE_B, PADES_BASELINE_T).forAll { level ->
			trySigning(document, second, level).shouldBeRight().signatureLevel shouldBe level.name
		}

		trySigning(document, second, PADES_BASELINE_LTA, lenient).shouldBeRight().signatureLevel shouldBe
			PADES_BASELINE_LTA.name
	}

	test("an earlier signature that a timestamp proves in time does not stop B-LTA") {
		scene.timestampTimes += scene.crlsIssued - 30.minutes
		val document = scene.plainPdf().signedBy(expired, PADES_BASELINE_T, lenient)
		scene.timestampTimes.shouldBeEmpty()

		listOf(document, document.signedBy(first)).forAll {
			trySigning(it, second, PADES_BASELINE_LTA).shouldBeRight().signatureLevel shouldBe PADES_BASELINE_LTA.name
		}
	}

	test("a renewal judges a document by its sound signatures, as if a broken one were not there") {
		val broken = changedSince()
		listOf(PADES_BASELINE_B, PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forAll { level ->
			val judged = assess(broken.signedBy(second, level))
			val alone = assess(scene.plainPdf().signedBy(second, level))

			judged.lostSignatures.map { it.copy(id = "") } shouldBe listOf(LostSignature("", "A First", null))
			judged.lostSignatures.single().isBroken.shouldBeTrue()
			judged.unpreserved.shouldBeEmpty()
			judged.need shouldBe alone.need
			judged.reason shouldBe alone.reason
			judged.dueAt shouldBe alone.dueAt
		}
	}

	mapOf<String, suspend () -> ByteArray>(
		"below B-LT" to { changedSince().signedBy(second) },
		"at B-LT" to {
			val document = changedSince()
			scene.timestampTimes += scene.crlsIssued - 30.minutes
			document.signedBy(second, PADES_BASELINE_LT)
		},
		"with an archive timestamp that is due" to {
			changedSince().signedBy(second, PADES_BASELINE_LTA, withShortServer)
		},
		"beside one whose certificate has expired too" to { changedSince(expired).signedBy(second) },
		"beside one whose revocation data cannot be had" to {
			scene.plainPdf().signedBy(unanswered).changed().signedBy(second)
		},
	).forEach { (name, document) ->
		test("a renewal archives the sound signature $name, and names the broken one once") {
			val file = fileWith(document())
			val run = renewalOf(file)

			val renewed = run().shouldNotBeNull()
			val bytes = file.readBytes()
			val again = run().shouldNotBeNull()

			listOf(renewed.renewed, renewed.errors, renewed.unrecoverable) shouldBe listOf(1, 0, 0)
			renewed.jobs.single().newlyLostSignatures shouldBe 1
			val warnings = renewed.jobs.single().files.single().warnings
			warnings.filter { "does not verify" in it }.single() shouldContain "contract.pdf: the signature of A "
			checkValid(bytes, "B Second", PADES_BASELINE_LTA)
			listOf(again.renewed, again.errors, again.skipped) shouldBe listOf(0, 0, 1)
			again.jobs.single().newlyLostSignatures shouldBe 0
			again.jobs.single().files.single().warnings.shouldBeEmpty()
			file.readBytes() shouldBe bytes
		}
	}

	listOf(PADES_BASELINE_B, PADES_BASELINE_LT).forEach { made ->
		test("a renewal archives a sound signature at ${made.name} beside one without a certificate, told of once") {
			if (made == PADES_BASELINE_LT) scene.timestampTimes += scene.crlsIssued - 30.minutes
			val file = fileWith(scene.plainPdf().signedBy(first).withoutCertificates().signedBy(second, made))
			val run = renewalOf(file)
			assess(file.readBytes()).lostSignatures.map { it.copy(id = "") } shouldBe
				listOf(LostSignature("", null, null))

			val renewed = run().shouldNotBeNull()
			val bytes = file.readBytes()
			val again = run().shouldNotBeNull()

			listOf(renewed.renewed, renewed.errors, renewed.unrecoverable) shouldBe listOf(1, 0, 0)
			renewed.jobs.single().files.single().warnings.filter { "verif" in it } shouldBe listOf(
				"contract.pdf: a signature cannot be preserved, as nobody can verify it: its signing certificate is " +
					"missing; the document is still renewed for its other signatures",
			)
			checkValid(bytes, "B Second", PADES_BASELINE_LTA)
			listOf(again.renewed, again.errors, again.skipped) shouldBe listOf(0, 0, 1)
			again.jobs.single().files.single().warnings.shouldBeEmpty()
			file.readBytes() shouldBe bytes
		}
	}

	test("a renewal still finds the data that keeps a signature beside a broken one or one without a certificate") {
		val signed = scene.plainPdf().signedBy(first, PADES_BASELINE_T)
		val earlier = listOf(scene.plainPdf(), signed.changed(), signed.withoutCertificates())
		val (alone, broken, unnamed) = earlier.map {
			scene.timestampTimes += scene.crlsIssued - 30.minutes
			val document = it.signedBy(expired, PADES_BASELINE_T, lenient)
			val file = fileWith(document)
			val lost = assess(document).lostSignatures.map { signature -> signature.signer }

			val renewed = renewalOf(file)().shouldNotBeNull()

			listOf(renewed.renewed, renewed.errors, renewed.unrecoverable) shouldBe listOf(1, 0, 0)
			lost to verdicts(file.readBytes()).getValue("A Expired")
		}

		listOf(alone, broken, unnamed).map { it.first } shouldBe listOf(emptyList(), listOf("A First"), listOf(null))
		listOf(broken, unnamed).map { it.second }.forAll { beside ->
			beside.signatureLevel shouldBe "PAdES-BASELINE-LTA"
			beside.let { it.indication to it.errors } shouldBe alone.second.let { it.indication to it.errors }
		}
	}

	test("a renewal says once that no signature of a document verifies, and leaves the document alone") {
		listOf(PADES_BASELINE_B, PADES_BASELINE_LTA).forAll { level ->
			val document = scene.plainPdf().signedBy(first, level).changed()
			val file = fileWith(document)
			val run = renewalOf(file)
			assess(document).let { it.need to it.reason } shouldBe
				(RenewalNeed.UNRECOVERABLE to RenewalReason.SIGNATURES_BROKEN)

			spentIn {
				val results = List(2) { run().shouldNotBeNull() }

				results.forAll { listOf(it.renewed, it.errors, it.unrecoverable) shouldBe listOf(0, 0, 1) }
				results.map { it.jobs.single().newlyUnrecoverable } shouldBe listOf(1, 0)
				val row = results.first().jobs.single().files.single()
				row.status shouldBe RenewFileStatus.Status.UNRECOVERABLE
				row.message.shouldNotBeNull() shouldContain "none of its signatures verifies"
			}.first shouldBe 0
			file.readBytes() shouldBe document
		}
	}

	test("the inspection of a document speaks of the signatures an extension helps") {
		val archived = scene.plainPdf().signedBy(second, PADES_BASELINE_LTA)
		val inspector = scene.archiving(authorities())

		val beside = inspector
			.getDocumentTimestampInfo(archived.signedBy(first).withChangedSignature(), config).shouldBeRight()
		beside.level shouldBe PADES_BASELINE_LTA
		beside.ltMaterialUsable.shouldBeTrue()
		inspector.getDocumentTimestampInfo(archived.signedBy(first).withoutCertificates(), config).shouldBeRight()
			.let { it.level to it.ltMaterialUsable } shouldBe (PADES_BASELINE_LTA to true)
	}

	test("the inspection of a document changed since counts no archive timestamp, as that does not verify either") {
		val archived = scene.plainPdf().signedBy(second, PADES_BASELINE_LTA)
		val inspector = scene.archiving(authorities())

		listOf(archived.changed(), changedSince())
			.map { inspector.getDocumentTimestampInfo(it, config).shouldBeRight().level } shouldBe
			listOf(PADES_BASELINE_LT, PADES_BASELINE_B)
	}
})
