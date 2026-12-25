package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.CertificateSourceType
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.service.http.commons.TimestampDataLoader
import eu.europa.esig.dss.service.tsp.OnlineTSPSource
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.validation.RevocationDataVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.spyk
import org.bouncycastle.asn1.x509.BasicConstraints
import java.security.KeyStore
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies on real documents that an OCSP answer whose signer may not answer for the certificate keeps no
 * newer revocation data from being downloaded (see [OcspResponderVerifier]): when a document is validated,
 * signed, extended and renewed. Honest documents cause exactly the requests they cause with DSS's own check.
 */
class NewerRevocationDataTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	val any = TrustedCertificateType.ANY
	val ca = TrustedCertificateType.CA
	val disregarded = LocalizableText.of(MessageKey.VALIDATION_OCSP_RESPONSE_DISREGARDED)
	val root = lab.authority("Root")
	val otherRoot = lab.authority("Other root")
	val issuing = lab.authority("Issuing CA", root)
	val tsaRoot = lab.authority("TSA root")
	val stamper = lab.certificate("Stamper", tsaRoot, timeStamping = true)
	val timeRoot = lab.authority("Time root")
	val trusted = arrayOf(root to ca, otherRoot to ca, tsaRoot to any, timeRoot to TrustedCertificateType.TSA)

	/** The factory with DSS's own check of revocation data in every verifier it builds. */
	val withDssCheck = spyk(lab.factory) {
		/** [result] with DSS's check. */
		fun unchecked(result: CertificateVerifierResult) = result.also {
			it.verifier.revocationDataVerifier = RevocationDataVerifier.createDefaultRevocationDataVerifier()
		}
		every { buildValidationCertificateVerifier(any(), any(), any()) } answers { unchecked(callOriginal()) }
		every { buildSigningCertificateVerifier(any(), any(), any()) } answers { unchecked(callOriginal()) }
		every { buildExtendCertificateVerifier(any(), any(), any()) } answers { unchecked(callOriginal()) }
	}

	/** What [action] returns and the paths it asked the server for, in alphabetical order. */
	suspend fun <T> requested(action: suspend () -> T): Pair<T, List<String>> {
		lab.requests.clear()
		return action() to lab.requests.sorted()
	}

	/** Everything the report says of this signature and its timestamps in words. */
	fun SignatureValidationResult.messages(): List<LocalizableText> =
		errors + warnings + timestamps.flatMap { it.errors + it.warnings }

	/**
	 * A certificate that was revoked three days ago, and a document signed the day after.
	 *
	 * @property subject The revoked certificate.
	 * @property issuer The authority that issued it, whose published revocation list names it.
	 * @property top The trusted root above it.
	 * @property document A signature that rests on it.
	 * @property older The revocation lists of its chain from before it was revoked.
	 */
	class Case(
		val subject: TestPki.Leaf,
		val issuer: TestPki.Leaf,
		val top: TestPki.Leaf,
		val document: ByteArray,
		val older: List<ByteArray>,
	)

	/** Publish that [issuer] revoked [subject]. */
	fun revoke(subject: TestPki.Leaf, issuer: TestPki.Leaf) {
		lab.published[lab.listPath(issuer)] = lab.revocationList(issuer, 0, subject to lab.day(-3))
	}

	/** The cases, by whose certificate was revoked. Each has an issuer of its own, as the lists differ. */
	val cases = buildMap {
		val signersIssuer = lab.authority("Signer's issuer", root)
		val signer = lab.certificate("Revoked signer", signersIssuer)
		revoke(signer, signersIssuer)
		put(
			"the signer's certificate",
			Case(
				signer,
				signersIssuer,
				root,
				lab.signed(signer, stamper, age = 2),
				listOf(signersIssuer, root, tsaRoot).map { lab.revocationList(it, age = 5) },
			),
		)
		val stampersIssuer = lab.authority("Stamper's issuer", tsaRoot)
		val revokedStamper = lab.certificate("Revoked stamper", stampersIssuer, timeStamping = true)
		revoke(revokedStamper, stampersIssuer)
		val expired = lab.certificate("Expired signer", issuing, until = lab.day(-1))
		put(
			"the timestamp's certificate",
			Case(
				revokedStamper,
				stampersIssuer,
				tsaRoot,
				lab.signed(expired, revokedStamper, age = 2),
				listOf(issuing, root, stampersIssuer, tsaRoot).map { lab.revocationList(it, age = 5) },
			),
		)
		val upper = lab.authority("Upper CA", root)
		val revokedIssuing = lab.authority("Revoked CA", upper)
		revoke(revokedIssuing, upper)
		val below = lab.certificate("Signer below", revokedIssuing)
		put(
			"the issuing authority's certificate",
			Case(
				revokedIssuing,
				upper,
				root,
				lab.signed(below, stamper, age = 2),
				listOf(revokedIssuing, upper, root, tsaRoot).map { lab.revocationList(it, age = 5) },
			),
		)
	}

	cases.forEach { (whose, case) ->
		mapOf(
			"another certificate of the same issuer" to { lab.certificate("Colleague", case.issuer) },
			"the responder of another trusted authority" to { lab.certificate("Other", otherRoot, ocspSigning = true) },
			"the certificate itself" to { case.subject },
			"a responder nobody trusts" to { lab.certificate("Nobody", ocspSigning = true) },
		).forEach { (who, answerer) ->
			test("an answer by $who does not hide that $whose was revoked")
				.config(timeout = 2.minutes, blockingTest = true) {
					val answer = lab.ocspResponse(case.subject, case.issuer, answerer())
					val (honest, before) = requested {
						lab.validate(lab.withRevocationData(case.document, case.older), *trusted).signatures.single()
					}

					val (signature, requests) = requested {
						lab.validate(lab.withRevocationData(case.document, case.older, listOf(answer)), *trusted)
							.signatures.single()
					}

					honest.indication shouldNotBe ValidationIndication.TOTAL_PASSED
					signature.indication shouldBe honest.indication
					signature.subIndication shouldBe honest.subIndication
					signature.messages() shouldContain disregarded
					requests shouldBe before
					requests shouldContain lab.listPath(case.issuer)
				}
		}
	}

	cases.forEach { (whose, case) ->
		mapOf(
			"a person with a certificate of version 1" to { lab.versionOne("Old person", case.issuer) },
			"an authority trusted for timestamps only" to { timeRoot },
			"another authority of the same root" to { lab.authority("Sibling CA", case.top) },
		).forEach { (who, outsider) ->
			test("copies issued by $who do not hide that $whose was revoked")
				.config(timeout = 2.minutes, blockingTest = true) {
					val issuer = outsider()
					val responder = lab.certificate("Responder", issuer, ocspSigning = true)
					val alongside = lab.copiesBy(issuer, case.issuer, case.top) + issuer
					val answer = lab.ocspResponse(case.subject, case.issuer, responder, alongside = alongside)

					val (signature, requests) = requested {
						lab.validate(lab.withRevocationData(case.document, case.older, listOf(answer)), *trusted)
							.signatures.single()
					}

					signature.indication shouldNotBe ValidationIndication.TOTAL_PASSED
					signature.messages() shouldContain disregarded
					requests shouldContain lab.listPath(case.issuer)
				}
		}
	}

	mapOf(
		"another certificate of the same issuer" to { lab.certificate("Colleague", issuing) },
		"the responder of another trusted authority" to { lab.certificate("Other", otherRoot, ocspSigning = true) },
		"the certificate itself" to { null },
		"a responder nobody trusts" to { lab.certificate("Nobody", ocspSigning = true) },
	).entries.forEachIndexed { number, (who, answerer) ->
		test("when $who answers online, the list is fetched").config(timeout = 2.minutes, blockingTest = true) {
			val issuer = lab.authority("Issuer $number", root)
			val signer = lab.certificate("Signer $number", issuer, ocspPath = "/ocsp/$number", listed = true)
			lab.published["/ocsp/$number"] = lab.ocspResponse(signer, issuer, answerer() ?: signer)
			val document = lab.signed(signer, stamper, age = 2)

			val (sound, requests) = requested { lab.validate(document, *trusted).signatures.single() }
			revoke(signer, issuer)
			val revoked = lab.validate(document, *trusted).signatures.single()

			sound.indication shouldBe ValidationIndication.TOTAL_PASSED
			sound.revocations.map { it.method } shouldBe listOf("CRL")
			requests shouldContain "/ocsp/$number"
			requests shouldContain lab.listPath(issuer)
			revoked.indication shouldNotBe ValidationIndication.TOTAL_PASSED
		}
	}

	test("when nothing newer can be had, the report says so whatever else the document holds")
		.config(timeout = 2.minutes, blockingTest = true) {
			val issuer = lab.authority("Silent issuer", root)
			val signer = lab.certificate("Signer", issuer)
			val older = listOf(issuer, root, tsaRoot).map { lab.revocationList(it, age = 5) }
			val forged = lab.ocspResponse(signer, issuer, lab.certificate("Colleague", issuer))
			lab.published.remove(lab.listPath(issuer))
			val document = lab.signed(signer, stamper, age = 2)

			val honest = lab.validate(lab.withRevocationData(document, older), *trusted).signatures.single()
			val signature = lab.validate(lab.withRevocationData(document, older, listOf(forged)), *trusted)
				.signatures.single()

			val missing = honest.messages().filterIsInstance<LocalizableText.Keyed>()
			missing.shouldNotBeEmpty()
			signature.messages().filterIsInstance<LocalizableText.Keyed>().filter { it != disregarded } shouldBe missing
		}

	test("a chain without a trusted certificate downloads nothing").config(timeout = 2.minutes, blockingTest = true) {
		val signer = lab.certificate("Untrusted", issuing, ocspPath = "/ocsp/untrusted", listed = true)
		val answer = lab.ocspResponse(signer, issuing, lab.certificate("Nobody", ocspSigning = true))
		lab.published["/ocsp/untrusted"] = answer
		val document = lab.signed(signer, stamper, age = 2)
		val older = listOf(issuing, root, tsaRoot).map { lab.revocationList(it, age = 5) }

		listOf(document, lab.withRevocationData(document, older, listOf(answer))).forEach { pdf ->
			val (report, requests) = requested { lab.validate(pdf, otherRoot to any) }

			requests.shouldBeEmpty()
			report.signatures.single().indication shouldBe ValidationIndication.INDETERMINATE
		}
	}

	/**
	 * A signer whose revocation status one kind of source tells.
	 *
	 * @property signer The signer.
	 * @property answers The OCSP answers about it.
	 * @property ofSigner What a validation asks for to know the status of its chain.
	 * @property ofResponder What a validation asks for to know the status of its responder.
	 */
	class Honest(
		val signer: TestPki.Leaf,
		val answers: List<ByteArray>,
		val ofSigner: List<String>,
		val ofResponder: List<String>,
	)

	/** The honest signers, by the source of their revocation status. */
	val honestSigners = buildMap {
		val signer = lab.certificate("Listed", issuing)
		put(
			"a revocation list",
			Honest(signer, emptyList(), listOf(lab.listPath(issuing), lab.listPath(root)), emptyList()),
		)
		listOf(true, false).forEach { noCheck ->
			val path = "/ocsp/honest/$noCheck"
			val asking = lab.certificate("Answered $noCheck", issuing, ocspPath = path, listed = true)
			val responder = lab.certificate("Responder $noCheck", issuing, ocspSigning = true, noCheck = noCheck)
			val answer = lab.ocspResponse(asking, issuing, responder)
			lab.published[path] = answer
			put(
				if (noCheck) "a responder without revocation data" else "a responder with revocation data",
				Honest(
					asking,
					listOf(answer),
					listOf(path, lab.listPath(root)),
					listOf(lab.listPath(issuing)).filterNot { noCheck },
				),
			)
		}
	}

	/** A B-LT document of [honest] with lists of the age [age], and with the answers unless they are too new. */
	fun longTerm(honest: Honest, age: Int = 0): ByteArray = lab.withRevocationData(
		lab.signed(honest.signer, stamper, age = 2),
		listOf(issuing, root, tsaRoot).map { lab.revocationList(it, age) },
		honest.answers.takeIf { age == 0 }.orEmpty(),
	)

	/** What a validation asks for to know the status of the timestamp authority. */
	val ofStamper = listOf(lab.listPath(tsaRoot))

	/** The documents of an honest signer and what their validation asks for, by the level. */
	val levels = mapOf<String, Pair<(Honest) -> ByteArray, (Honest) -> List<String>>>(
		"B-B" to Pair({ lab.signed(it.signer, age = 2) }, { it.ofSigner + it.ofResponder }),
		"B-T" to Pair({ lab.signed(it.signer, stamper, age = 2) }, { it.ofSigner + it.ofResponder + ofStamper }),
		"old B-LT" to Pair({ longTerm(it, age = 5) }, { it.ofSigner + it.ofResponder + ofStamper }),
		"B-LT" to Pair({ longTerm(it) }, { it.ofResponder + ofStamper }),
		"B-LTA" to Pair({ lab.stamped(longTerm(it), stamper, age = 1) }, { ofStamper }),
	)

	honestSigners.forEach { (source, honest) ->
		levels.forEach { (level, expectation) ->
			test("validating a $level document with $source asks for no more than with DSS's own check")
				.config(timeout = 2.minutes, blockingTest = true) {
					val (document, expected) = expectation
					val pdf = document(honest)

					val (report, requests) = requested { lab.validate(pdf, *trusted) }
					val (_, today) = requested { lab.validate(pdf, *trusted, services = withDssCheck) }

					report.signatures.single().indication shouldBe ValidationIndication.TOTAL_PASSED
					requests shouldBe today
					requests shouldContainExactlyInAnyOrder expected(honest)
				}
		}
	}

	/** The lab's factory when a trusted list names [responder]. */
	fun listing(responder: TestPki.Leaf): DssServiceFactory {
		val list = object : CommonTrustedCertificateSource() {
			override fun getCertificateSourceType(): CertificateSourceType = CertificateSourceType.TRUSTED_LIST
		}.apply { addCertificate(DSSUtils.loadCertificate(responder.certificate.encoded)) }
		return spyk(lab.factory) {
			every { buildValidationCertificateVerifier(any(), any(), any()) } answers {
				callOriginal().also { it.verifier.addTrustedCertSources(list) }
			}
		}
	}

	mapOf("a trusted list names" to true, "the user trusts" to false).forEach { (who, byList) ->
		test("a responder that $who needs no revocation list beside its answer")
			.config(timeout = 2.minutes, blockingTest = true) {
				val path = "/ocsp/local/$byList"
				val signer = lab.certificate("Answered", issuing, ocspPath = path, listed = true)
				val responder = lab.certificate("Local responder", ocspSigning = !byList)
				lab.published[path] = lab.ocspResponse(signer, issuing, responder)
				val pdf = lab.signed(signer, stamper, age = 2)

				val (report, requests) = requested {
					if (byList) {
						lab.validate(pdf, *trusted, services = listing(responder))
					} else {
						lab.validate(pdf, *trusted, responder to any)
					}
				}

				report.signatures.single().indication shouldBe ValidationIndication.TOTAL_PASSED
				requests shouldContainExactlyInAnyOrder listOf(path, lab.listPath(root)) + ofStamper
			}
	}

	test("a responder under a renewed key that only the network gives is accepted for one request")
		.config(timeout = 2.minutes, blockingTest = true) {
			val renewed = lab.authority("Issuing CA", root)
			lab.published["/renewed"] = renewed.certificate.encoded
			val signer = lab.certificate("Renewed signer", issuing, ocspPath = "/ocsp/renewed", listed = true)
			val responder = lab.certificate("New responder", renewed, ocspSigning = true, issuerPath = "/renewed")
			lab.published["/ocsp/renewed"] = lab.ocspResponse(signer, issuing, responder)
			val pdf = lab.signed(signer, stamper, age = 2)

			val (report, requests) = requested { lab.validate(pdf, *trusted) }
			val (_, today) = requested { lab.validate(pdf, *trusted, services = withDssCheck) }

			report.signatures.single().indication shouldBe ValidationIndication.TOTAL_PASSED
			report.signatures.single().revocations.map { it.method } shouldBe listOf("OCSP")
			requests shouldBe today
			requests.count { it == "/renewed" } shouldBe 1
			requests shouldNotContain lab.listPath(issuing)
		}

	test("a responder that answers for itself holds nothing up").config(timeout = 2.minutes, blockingTest = true) {
		val issuer = lab.authority("Issuer of itself", root)
		val signer = lab.certificate("Asking", issuer, ocspPath = "/ocsp/asking", listed = true)
		val responder = lab.certificate(
			"Own judge",
			issuer,
			ocspSigning = true,
			noCheck = false,
			ocspPath = "/ocsp/own",
			listed = true,
		)
		lab.published["/ocsp/asking"] = lab.ocspResponse(signer, issuer, responder)
		lab.published["/ocsp/own"] = lab.ocspResponse(responder, issuer, responder)
		val pdf = lab.signed(signer, stamper, age = 2)

		val (report, requests) = requested { lab.validate(pdf, *trusted) }
		val (_, today) = requested { lab.validate(pdf, *trusted, services = withDssCheck) }

		report.signatures.single().indication shouldBe ValidationIndication.TOTAL_PASSED
		requests shouldBe today
	}

	test("an answer that brings its responder's issuer along needs nothing else")
		.config(timeout = 2.minutes, blockingTest = true) {
			val renewed = lab.authority("Issuing CA", root)
			val path = "/ocsp/alongside"
			val signer = lab.certificate("Told online", issuing, ocspPath = path, listed = true)
			val responder = lab.certificate("Newer responder", renewed, ocspSigning = true)
			val answer = lab.ocspResponse(signer, issuing, responder, alongside = listOf(renewed))
			lab.published[path] = answer
			val document = lab.signed(signer, stamper, age = 2)

			listOf(document, lab.withRevocationData(document, ocspResponses = listOf(answer))).forEach { pdf ->
				val (report, requests) = requested { lab.validate(pdf, *trusted) }
				val (_, today) = requested { lab.validate(pdf, *trusted, services = withDssCheck) }

				report.signatures.single().indication shouldBe ValidationIndication.TOTAL_PASSED
				report.signatures.single().revocations.map { it.method } shouldBe listOf("OCSP")
				requests shouldBe today
				requests shouldNotContain lab.listPath(issuing)
			}
		}

	test("a signer whose issuer is only in the answer costs no more requests than with DSS's own check")
		.config(timeout = 2.minutes, blockingTest = true) {
			val path = "/ocsp/lonely"
			val signer = lab.certificate("Lonely", issuing, ocspPath = path, listed = true)
			val responder = lab.certificate("Bringing responder", issuing, ocspSigning = true)
			val answer = lab.ocspResponse(signer, issuing, responder, alongside = listOf(issuing))
			lab.published[path] = answer
			val document = lab.signed(lab.withoutIssuers(signer), stamper, age = 2)

			listOf(document, lab.withRevocationData(document, ocspResponses = listOf(answer))).forEach { pdf ->
				val (report, requests) = requested { lab.validate(pdf, *trusted) }
				val (expected, today) = requested { lab.validate(pdf, *trusted, services = withDssCheck) }

				report.signatures.single().indication shouldBe expected.signatures.single().indication
				requests shouldBe today
			}
		}

	mapOf(
		"a copy that an authority trusted for timestamps only made of the issuer's certificate" to
			(timeRoot to lab.day(-300)),
		"a second certificate of the issuer from another trusted root, which DSS takes for no issuer," to
			(otherRoot to lab.day(1)),
	).entries.forEachIndexed { number, (what, copy) ->
		test("when $what lies in the answer alone, the revocation list decides")
			.config(timeout = 2.minutes, blockingTest = true) {
				val (other, from) = copy
				val issuer = lab.authority("Twice issued $number", root)
				val signer = lab.certificate("Signer", issuer)
				val responder = lab.certificate("Responder", other, ocspSigning = true)
				val copies = lab.copiesBy(other, issuer, from = from)
				val answer = lab.ocspResponse(signer, issuer, responder, alongside = copies)
				val document =
					lab.withRevocationData(lab.signed(signer, stamper, age = 2), ocspResponses = listOf(answer))
				val compared = lab.comparedAnswers

				val (sound, requests) = requested { lab.validate(document, *trusted).signatures.single() }
				revoke(signer, issuer)
				val revoked = lab.validate(document, *trusted).signatures.single()

				lab.comparedAnswers shouldBeGreaterThan compared
				requests shouldContain lab.listPath(issuer)
				sound.indication shouldBe ValidationIndication.TOTAL_PASSED
				sound.revocations.filter { it.accepted == true }.map { it.method } shouldContain "CRL"
				revoked.indication shouldNotBe ValidationIndication.TOTAL_PASSED
				revoked.revocations.filter { it.revoked }.map { it.method } shouldBe listOf("CRL")
			}
	}

	val config = ResolvedConfig.resolve(
		GlobalConfig(
			validation = ValidationConfig(useEuLotl = false),
			timestampServer = TimestampServerConfig(url = "http://127.0.0.1:1/"),
		),
		null,
		null,
	).shouldBeRight()
	val anchors = trusted.map { (leaf, type) -> ResolvedTrustAnchor("", type, leaf.certificate.encoded) }

	/** The service that [verifier] and a timestamp server of [stamper] at [url] make. */
	fun service(verifier: CommonCertificateVerifier, url: String) = PAdESService(verifier).apply {
		setPdfObjFactory(PdfBoxNativeObjectFactory())
		setTspSource(OnlineTSPSource(url).apply { setDataLoader(TimestampDataLoader()) })
	}

	/** Sign a document as [signer] at B-LTA with the verifier that [services] builds. */
	fun signedByApp(signer: TestPki.Leaf, services: DssServiceFactory): ByteArray =
		LocalTestTsa.start(stamper.p12, lab.password).use { tsa ->
			val service = service(services.buildSigningCertificateVerifier(config, anchors).verifier, tsa.url)
			Pkcs12SignatureToken(signer.p12, KeyStore.PasswordProtection(lab.password.toCharArray())).use { token ->
				val key = token.keys.single()
				val parameters = PAdESSignatureParameters().apply {
					signatureLevel = eu.europa.esig.dss.enumerations.SignatureLevel.PAdES_BASELINE_LTA
					digestAlgorithm = DigestAlgorithm.SHA256
					signingCertificate = key.certificate
					certificateChain = key.certificateChain.toList()
				}
				val document = InMemoryDocument(lab.blankPdf())
				val value = token.sign(service.getDataToSign(document, parameters), parameters.digestAlgorithm, key)
				service.signDocument(document, parameters, value).openStream().use { it.readBytes() }
			}
		}

	/** Extend [document] to B-LTA with the verifier that [services] builds. */
	fun extendedByApp(document: ByteArray, services: DssServiceFactory): ByteArray =
		LocalTestTsa.start(stamper.p12, lab.password).use { tsa ->
			val parameters = PAdESSignatureParameters().apply {
				signatureLevel = eu.europa.esig.dss.enumerations.SignatureLevel.PAdES_BASELINE_LTA
			}
			service(services.buildExtendCertificateVerifier(config, anchors).verifier, tsa.url)
				.extendDocument(InMemoryDocument(document), parameters).openStream().use { it.readBytes() }
		}

	honestSigners.forEach { (source, honest) ->
		test("signing and extending with $source ask for nothing more than with DSS's own check")
			.config(timeout = 2.minutes, blockingTest = true) {
				val timestamped = lab.signed(honest.signer, stamper, age = 2)
				listOf<(DssServiceFactory) -> ByteArray>(
					{ signedByApp(honest.signer, it) },
					{ extendedByApp(timestamped, it) },
				).forEach { action ->
					val (document, requests) = requested { action(lab.factory) }
					val (_, today) = requested { action(withDssCheck) }

					requests shouldBe today
					requests.shouldNotBeEmpty()
					lab.validate(document, *trusted).signatures.single().indication shouldBe
						ValidationIndication.TOTAL_PASSED
				}
			}
	}

	/** The methods of the revocation data that [document] holds for its signer. */
	suspend fun embedded(document: ByteArray): List<String> =
		lab.validate(document, *trusted).signatures.single().revocations.filter { it.embedded }.map { it.method }

	test("signing and extending embed the revocation list instead of an answer that does not count")
		.config(timeout = 2.minutes, blockingTest = true) {
			val signer = lab.certificate("Misjudged", issuing, ocspPath = "/ocsp/misjudged", listed = true)
			lab.published["/ocsp/misjudged"] = lab.ocspResponse(signer, issuing, lab.certificate("Colleague", issuing))

			embedded(signedByApp(signer, lab.factory)) shouldBe listOf("CRL")
			embedded(extendedByApp(lab.signed(signer, stamper, age = 2), lab.factory)) shouldBe listOf("CRL")
		}

	test("renewal replaces an answer that does not count before it seals the document")
		.config(timeout = 4.minutes, blockingTest = true) {
			val issuer = lab.authority("Renewal's issuer", root)
			val signer = lab.certificate("Renewed", issuer)
			val responder = lab.certificate("Responder", issuer, ocspSigning = true)
			val signed = lab.signed(signer, stamper, age = 2)
			val lists = listOf(root, tsaRoot).map { lab.revocationList(it) }
			val honest = lab.withRevocationData(signed, lists, listOf(lab.ocspResponse(signer, issuer, responder)))
			val forged = lab.withRevocationData(
				signed,
				lists,
				listOf(lab.ocspResponse(signer, issuer, lab.certificate("Other", otherRoot, ocspSigning = true))),
			)
			val repository = lab.archiving(*trusted)

			/** Why renewal wants to work on [document]. */
			suspend fun reason(document: ByteArray): RenewalReason? {
				val file = tempfile(suffix = ".pdf").apply { writeBytes(document) }
				return repository.needsArchivalRenewal(file.path, 30, config).shouldBeRight().reason
			}

			/** What renewal makes of [document] when it collects its revocation data again. */
			suspend fun refreshed(document: ByteArray): ArchivingResult = repository.extendDocument(
				ArchivingParameters(document, "document.pdf", SignatureLevel.PADES_BASELINE_LT, config),
			).shouldBeRight()

			reason(honest) shouldBe RenewalReason.LT_NOT_SEALED
			reason(forged) shouldBe RenewalReason.LT_REFRESH_NEEDED
			repository.getDocumentTimestampInfo(honest, config).shouldBeRight().ltMaterialUsable shouldBe true
			repository.getDocumentTimestampInfo(forged, config).shouldBeRight().ltMaterialUsable shouldBe false

			val result = refreshed(forged)
			withClue(result.annotatedWarnings) { result.revocationDataMissing shouldBe false }
			reason(result.outputBytes) shouldBe RenewalReason.LT_NOT_SEALED

			lab.published.remove(lab.listPath(issuer))
			refreshed(forged).revocationDataMissing shouldBe true
		}
})
