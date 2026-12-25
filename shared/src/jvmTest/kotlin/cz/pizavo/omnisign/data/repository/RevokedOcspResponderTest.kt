package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.x509.tsp.TSPSource
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk
import java.util.Date
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies on real documents that an OCSP answer counts for nothing once the certificate of its responder was
 * revoked, unless a timestamp proves that the answer is older than that. The responder may answer for the
 * certificate but for that, every answer says that the certificate is good, and the signature is sound except
 * for what the revocation data says.
 */
class RevokedOcspResponderTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	val ca = TrustedCertificateType.CA
	val disregarded = LocalizableText.of(MessageKey.VALIDATION_OCSP_RESPONSE_DISREGARDED)
	val root = lab.authority("Root")
	val issuing = lab.authority("Issuing CA", root)
	val tsaRoot = lab.authority("TSA root")
	val stamper = lab.certificate("Stamper", tsaRoot, timeStamping = true)
	val responder = lab.certificate("Responder", root, ocspSigning = true, noCheck = false, listed = true)
	val exempt = lab.certificate("Exempt responder", root, ocspSigning = true, listed = true)
	val signer = lab.certificate("Signer", issuing, ocspPath = "/nobody")
	val signed = lab.signed(signer, stamper, age = 3)
	val trusted = arrayOf(root to ca, tsaRoot to TrustedCertificateType.ANY)
	val trustedForAll = arrayOf(root to TrustedCertificateType.ANY, tsaRoot to TrustedCertificateType.ANY)

	/** The time [hours] hours ago. */
	fun hoursAgo(hours: Int) = Date(System.currentTimeMillis() - hours.hours.inWholeMilliseconds)

	/** The revocation list of the root that says both responders were revoked [hours] hours ago. */
	fun listOfRoot(hours: Int): ByteArray =
		lab.revocationList(root, 0, responder to hoursAgo(hours), exempt to hoursAgo(hours))

	/** What [answerer] answered about [subject] [hours] hours ago, as its answer says. */
	fun answer(
		hours: Int = 0,
		subject: TestPki.Leaf = signer,
		issuer: TestPki.Leaf = issuing,
		answerer: TestPki.Leaf = responder,
	): ByteArray = lab.ocspResponse(subject, issuer, answerer, made = hoursAgo(hours), asOf = hoursAgo(hours))

	/** What the report says of the only signature of [document]. */
	suspend fun judged(
		document: ByteArray,
		vararg trust: Pair<TestPki.Leaf, TrustedCertificateType> = trusted,
	): SignatureValidationResult = lab.validate(document, *trust).signatures.single()

	/** Check that nothing tells of this signature's certificate, because the answer about it does not count. */
	fun SignatureValidationResult.shouldLackTheAnswer() {
		indication shouldBe ValidationIndication.INDETERMINATE
		errors.first() shouldBe disregarded
		revocations.map { it.method to it.accepted } shouldBe listOf("OCSP" to false)
	}

	/** Check that this signature passed with the answer about its certificate. */
	fun SignatureValidationResult.shouldPassWithTheAnswer() {
		indication shouldBe ValidationIndication.TOTAL_PASSED
		errors + warnings shouldNotContain disregarded
		revocations.map { it.method to it.accepted } shouldBe listOf("OCSP" to true)
	}

	afterTest {
		listOf(root, issuing).forEach { lab.published[lab.listPath(it)] = lab.revocationList(it) }
	}

	test("an answer from after the revocation counts for nothing, whether the document or its issuer tells of it")
		.config(timeout = 2.minutes, blockingTest = true) {
			val telling = lab.withRevocationData(signed, listOf(listOfRoot(hours = 24)), listOf(answer()))
			val silent = lab.withRevocationData(signed, ocspResponses = listOf(answer()))

			judged(telling).shouldLackTheAnswer()
			judged(silent).shouldPassWithTheAnswer()
			lab.published[lab.listPath(root)] = listOfRoot(hours = 24)
			judged(silent).shouldLackTheAnswer()
		}

	test("an answer from after the revocation is no data to seal a document with")
		.config(timeout = 2.minutes, blockingTest = true) {
			val config = ResolvedConfig
				.resolve(GlobalConfig(validation = ValidationConfig(useEuLotl = false)), null, null).shouldBeRight()

			listOf(lab.revocationList(root) to true, listOfRoot(hours = 24) to false).forEach { (list, usable) ->
				val lists = listOf(list, lab.revocationList(tsaRoot))
				val document = lab.withRevocationData(signed, lists, listOf(answer()))
				val info = lab.archiving(*trusted).getDocumentTimestampInfo(document, config).shouldBeRight()

				info.containsLtData shouldBe true
				info.ltMaterialUsable shouldBe usable
			}
		}

	test("an answer does not make a revoked signer good again").config(timeout = 2.minutes, blockingTest = true) {
		val revoked = lab.certificate("Revoked signer", issuing, ocspPath = "/nobody", listed = true)
		val lists = listOf(listOfRoot(hours = 24), lab.revocationList(issuing, 1, revoked to lab.day(-5)))
		val document = lab.signed(revoked, stamper, age = 3)

		val signature = judged(lab.withRevocationData(document, lists, listOf(answer(subject = revoked))))

		signature.indication shouldNotBe ValidationIndication.TOTAL_PASSED
		signature.errors.first() shouldBe disregarded
	}

	test("the time in an answer does not prove that it is older than the revocation")
		.config(timeout = 2.minutes, blockingTest = true) {
			judged(lab.withRevocationData(signed, listOf(listOfRoot(hours = 24)), listOf(answer(hours = 48))))
				.shouldLackTheAnswer()
		}

	test("an archive timestamp from before the revocation proves the age of an answer, a later one does not")
		.config(timeout = 2.minutes, blockingTest = true) {
			val document = lab.withRevocationData(signed, ocspResponses = listOf(answer(hours = 48)))
			val stamped = lab.stamped(document, stamper, age = 1)

			lab.published[lab.listPath(root)] = listOfRoot(hours = 12)
			judged(stamped).shouldPassWithTheAnswer()
			lab.published[lab.listPath(root)] = listOfRoot(hours = 36)
			judged(stamped).shouldLackTheAnswer()
		}

	test("an archive timestamp nobody trusts proves nothing").config(timeout = 2.minutes, blockingTest = true) {
		val stranger = lab.certificate("Stranger", lab.authority("Strange root"), timeStamping = true)
		val document = lab.withRevocationData(signed, ocspResponses = listOf(answer(hours = 48)))
		val stamped = lab.stamped(document, stranger, age = 1)
		lab.published[lab.listPath(root)] = listOfRoot(hours = 12)

		judged(stamped).shouldLackTheAnswer()
	}

	test("a revoked responder cannot vouch for the timestamp that would prove the age of its answers")
		.config(timeout = 2.minutes, blockingTest = true) {
			val vouchedFor = lab.certificate("Vouched for", root, timeStamping = true, ocspPath = "/nobody")
			val answers = listOf(answer(hours = 48), answer(hours = 48, subject = vouchedFor, issuer = root))
			val signedToo = lab.signed(signer, vouchedFor, age = 3)
			val document =
				lab.stamped(lab.withRevocationData(signedToo, ocspResponses = answers), vouchedFor, age = 1)

			judged(document, *trustedForAll).shouldPassWithTheAnswer()
			lab.published[lab.listPath(root)] = listOfRoot(hours = 12)
			judged(document, *trustedForAll).shouldLackTheAnswer()
		}

	test("the revocation list is asked for when a timestamp proves only that the responder is older")
		.config(timeout = 2.minutes, blockingTest = true) {
			val revoked = lab.certificate("Revoked signer", issuing, ocspPath = "/nobody", listed = true)
			val signedByResponder = lab.signed(responder, stamper, age = 3)
			val signedTwice = lab.signed(revoked, stamper, age = 2, document = signedByResponder)
			val document = lab.withRevocationData(signedTwice, ocspResponses = listOf(answer(subject = revoked)))
			lab.published[lab.listPath(root)] = listOfRoot(hours = 12)
			lab.published[lab.listPath(issuing)] = lab.revocationList(issuing, 0, revoked to lab.day(-5))

			val signature = lab.validate(document, *trusted).signatures.single { "Revoked signer" in it.signedBy }

			signature.indication shouldNotBe ValidationIndication.TOTAL_PASSED
			signature.revocations.map { it.method to it.revoked } shouldContain ("CRL" to true)
		}

	test("nobody asks about a responder that is trusted itself or whose issuer says not to")
		.config(timeout = 2.minutes, blockingTest = true) {
			val lists = listOf(listOfRoot(hours = 24))

			judged(lab.withRevocationData(signed, lists, listOf(answer(answerer = exempt)))).shouldPassWithTheAnswer()
			judged(lab.withRevocationData(signed, lists, listOf(answer())), *trusted, responder to ca)
				.shouldPassWithTheAnswer()
		}

	test("a signature that is sound by a revocation list keeps its verdict and warns of the answer")
		.config(timeout = 2.minutes, blockingTest = true) {
			val listed = lab.certificate("Listed signer", issuing, ocspPath = "/nobody", listed = true)
			val document = lab.signed(listed, stamper, age = 3)
			val lists = listOf(listOfRoot(hours = 24), lab.revocationList(issuing))

			val signature = judged(lab.withRevocationData(document, lists, listOf(answer(subject = listed))))

			signature.indication shouldBe ValidationIndication.TOTAL_PASSED
			signature.warnings shouldContain disregarded
		}

	val signedByResponder = lab.signed(responder, stamper, age = 3)

	/** The document that the responder signed three days ago, and [leaf] the same day. */
	fun signedAfterResponder(leaf: TestPki.Leaf = signer): ByteArray =
		lab.signed(leaf, stamper, age = 3, document = signedByResponder)

	/** What the report says of the signature of [leaf] in [document]. */
	suspend fun judgedFor(document: ByteArray, leaf: TestPki.Leaf = signer): SignatureValidationResult {
		val name = leaf.certificate.subjectX500Principal.name.removePrefix("CN=")
		return lab.validate(document, *trusted).signatures.single { name in it.signedBy }
	}

	val lateRevoked = lab.certificate("Revoked signer", issuing, ocspPath = "/nobody", listed = true)
	val oldList = lab.revocationList(root, age = 2)

	/**
	 * A document that hides that its responder was revoked twelve hours ago, and its signer before signing: its
	 * list is from after the responder signed it and from before that revocation, and the answer is from today.
	 */
	val hiding by lazy {
		val lists = listOf(oldList, lab.revocationList(tsaRoot, age = 2))
		lab.withRevocationData(signedAfterResponder(lateRevoked), lists, listOf(answer(subject = lateRevoked)))
	}

	/** Publish that both were revoked, and forget the requests so far. */
	fun publishRevocations() {
		lab.published[lab.listPath(root)] = listOfRoot(hours = 12)
		lab.published[lab.listPath(issuing)] = lab.revocationList(issuing, 0, lateRevoked to lab.day(-5))
		lab.requests.clear()
	}

	test("a list in the document that is older than the answer does not hide that its responder was revoked")
		.config(timeout = 2.minutes, blockingTest = true) {
			publishRevocations()

			val signature = judgedFor(hiding, lateRevoked)

			signature.indication shouldNotBe ValidationIndication.TOTAL_PASSED
			signature.revocations.map { Triple(it.method, it.revoked, it.accepted) } shouldContainExactlyInAnyOrder
				listOf(Triple("CRL", true, true), Triple("OCSP", false, false))
			listOf(root, issuing).forEach { issuer ->
				lab.requests.count { it == lab.listPath(issuer) } shouldBe 1
			}
		}

	test("an answer that DSS needs nothing from is checked for its responder as well")
		.config(timeout = 2.minutes, blockingTest = true) {
			val old = lab.ocspResponse(lateRevoked, issuing, responder, made = hoursAgo(0), asOf = hoursAgo(96))
			val document = lab.withRevocationData(signedAfterResponder(lateRevoked), listOf(oldList), listOf(old))
			publishRevocations()

			val signature = judgedFor(document, lateRevoked)

			signature.indication shouldNotBe ValidationIndication.TOTAL_PASSED
			signature.revocations.map { Triple(it.method, it.revoked, it.accepted) } shouldContainExactlyInAnyOrder
				listOf(Triple("CRL", true, true), Triple("OCSP", false, false))
		}

	test("a later answer does not outdo the list in the document that revoked its signer")
		.config(timeout = 2.minutes, blockingTest = true) {
			val lists = listOf(oldList, lab.revocationList(issuing, 1, lateRevoked to lab.day(-5)))
			val answers = listOf(answer(subject = lateRevoked))
			val document = lab.withRevocationData(signedAfterResponder(lateRevoked), lists, answers)
			publishRevocations()

			val signature = judgedFor(document, lateRevoked)

			signature.indication shouldNotBe ValidationIndication.TOTAL_PASSED
			signature.revocations.map { Triple(it.method, it.revoked, it.accepted) } shouldContainExactlyInAnyOrder
				listOf(Triple("CRL", true, true), Triple("OCSP", false, false))
		}

	test("a fresh answer counts whether or not something newer on its responder can be had")
		.config(timeout = 2.minutes, blockingTest = true) {
			val document = lab.withRevocationData(signedAfterResponder(), listOf(oldList), listOf(answer()))

			listOf(oldList, lab.revocationList(root), null).forEach { published ->
				if (published == null) lab.published.remove(lab.listPath(root))
				else lab.published[lab.listPath(root)] = published
				lab.requests.clear()

				judgedFor(document).shouldPassWithTheAnswer()
				lab.requests shouldContain lab.listPath(root)
			}
		}

	test("nothing is asked about a responder whose issuer says not to")
		.config(timeout = 2.minutes, blockingTest = true) {
			val document = lab.withRevocationData(
				lab.signed(signer, stamper, age = 3, document = lab.signed(exempt, stamper, age = 3)),
				listOf(oldList),
				listOf(answer(answerer = exempt)),
			)
			lab.published[lab.listPath(root)] = listOfRoot(hours = 12)
			lab.requests.clear()

			judgedFor(document).shouldPassWithTheAnswer()
			lab.requests shouldNotContain lab.listPath(root)
		}

	test("an archived answer counts offline and after its responder was revoked or its certificate expired")
		.config(timeout = 2.minutes, blockingTest = true) {
			val expired =
				lab.certificate("Expired responder", root, ocspSigning = true, noCheck = false, until = hoursAgo(12))

			listOf(responder, expired).forEach { answerer ->
				val signedFirst = lab.signed(answerer, stamper, age = 3)
				val document = lab.withRevocationData(
					lab.signed(signer, stamper, age = 3, document = signedFirst),
					listOf(oldList),
					listOf(answer(hours = 40, answerer = answerer)),
				)
				val archived = lab.stamped(document, stamper, age = 1)

				lab.published[lab.listPath(root)] = lab.revocationList(root, 0, answerer to hoursAgo(18))
				judgedFor(archived).shouldPassWithTheAnswer()
				lab.published[lab.listPath(root)] = lab.revocationList(root)
				judgedFor(archived).shouldPassWithTheAnswer()
				lab.published.remove(lab.listPath(root))
				judgedFor(archived).shouldPassWithTheAnswer()
				lab.published[lab.listPath(root)] = lab.revocationList(root, 0, answerer to hoursAgo(36))
				judgedFor(archived).shouldLackTheAnswer()
			}
		}

	test("signing and extending ask for newer data on a responder once and embed it")
		.config(timeout = 2.minutes, blockingTest = true) {
			val config = ResolvedConfig
				.resolve(GlobalConfig(validation = ValidationConfig(useEuLotl = false)), null, null).shouldBeRight()
			val anchors = trusted.map { (leaf, type) -> ResolvedTrustAnchor("", type, leaf.certificate.encoded) }
			val parameters = PAdESSignatureParameters().apply { signatureLevel = SignatureLevel.PAdES_BASELINE_LT }

			listOf(
				lab.factory.buildSigningCertificateVerifier(config, anchors),
				lab.factory.buildExtendCertificateVerifier(config, anchors),
			).forEach { (verifier) ->
				publishRevocations()
				val service = PAdESService(verifier).apply {
					setPdfObjFactory(PdfBoxNativeObjectFactory())
					setTspSource(mockk<TSPSource>())
				}
				val extended = service.extendDocument(InMemoryDocument(hiding), parameters).openStream()
					.use { it.readBytes() }
				val asked = listOf(root, issuing).map { issuer -> lab.requests.count { it == lab.listPath(issuer) } }
				listOf(root, issuing).forEach { lab.published.remove(lab.listPath(it)) }

				asked shouldBe listOf(1, 1)
				judgedFor(extended, lateRevoked).revocations.map { it.method to it.accepted }
					.shouldContainExactlyInAnyOrder("CRL" to true, "OCSP" to false)
			}
		}

	test("the renewal check takes the document as it stands and downloads nothing")
		.config(timeout = 2.minutes, blockingTest = true) {
			val config = ResolvedConfig
				.resolve(GlobalConfig(validation = ValidationConfig(useEuLotl = false)), null, null).shouldBeRight()
			publishRevocations()

			val info = lab.archiving(*trusted).getDocumentTimestampInfo(hiding, config).shouldBeRight()

			info.containsLtData shouldBe true
			info.ltMaterialUsable shouldBe true
			lab.requests.shouldBeEmpty()
		}
})
