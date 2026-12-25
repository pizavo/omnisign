package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.e2e.TestPki
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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

	afterTest { lab.published[lab.listPath(root)] = lab.revocationList(root) }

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
})
