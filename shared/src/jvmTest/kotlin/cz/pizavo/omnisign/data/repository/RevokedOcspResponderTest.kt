package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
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
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.x509.tsp.TSPSource
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk
import org.bouncycastle.cert.ocsp.CertificateStatus
import org.slf4j.LoggerFactory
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

	/** What the report says of the signature of [leaf] in [document] when [others] are trusted as well. */
	suspend fun judgedFor(
		document: ByteArray,
		leaf: TestPki.Leaf = signer,
		vararg others: Pair<TestPki.Leaf, TrustedCertificateType>,
	): SignatureValidationResult {
		val name = leaf.certificate.subjectX500Principal.name.removePrefix("CN=")
		return lab.validate(document, *trusted, *others).signatures.single { name in it.signedBy }
	}

	/** Check that this signature did not pass, because a list says that its certificate was revoked. */
	fun SignatureValidationResult.shouldRestOnTheList() {
		indication shouldNotBe ValidationIndication.TOTAL_PASSED
		revocations.map { Triple(it.method, it.revoked, it.accepted) } shouldContainExactlyInAnyOrder
			listOf(Triple("CRL", true, true), Triple("OCSP", false, false))
	}

	/** How often the lists of the root and of the issuing authority were asked for. */
	fun listRequests(): List<Int> =
		listOf(root, issuing).map { issuer -> lab.requests.count { it == lab.listPath(issuer) } }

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

	val otherRoot = lab.authority("Other root")
	val person = lab.certificate("Person", otherRoot)
	val otherStamper = lab.certificate("Other stamper", otherRoot, timeStamping = true)
	val any = TrustedCertificateType.ANY

	/** A timestamp authority on whose certificate no revocation data can be had. */
	val silent = lab.certificate("Silent stamper", otherRoot, timeStamping = true, ocspPath = "/nobody")

	/** Those whose certificates show that their timestamp proves nothing, each with what the root is trusted for. */
	val impostors = listOf(
		person to ca,
		person to any,
		otherStamper to ca,
		lab.certificate("Stamper of a person", person, timeStamping = true) to any,
	)

	/** The list of [issuer] from [hours] hours ago, which names nobody. */
	fun goodList(issuer: TestPki.Leaf, hours: Int): ByteArray = TestPki(issuer.certificate, issuer.privateKey)
		.buildCrl(hoursAgo(hours), lab.day(30), expiredCertsOnCRL = lab.day(-365)).encoded

	test("a timestamp that the verdict does not accept hides nothing")
		.config(timeout = 4.minutes, blockingTest = true) {
			(impostors + (silent to any)).forEachIndexed { number, (impostor, type) ->
				val document = lab.stampedByAnyone(hiding, impostor, made = hoursAgo(50))
				publishRevocations()

				val signature = judgedFor(document, lateRevoked, otherRoot to type)

				withClue(number) {
					signature.shouldRestOnTheList()
					listRequests() shouldBe listOf(1, 1)
				}
			}
		}

	test("a timestamp that the verdict accepts spares an answer the question")
		.config(timeout = 2.minutes, blockingTest = true) {
			val unit = lab.authority("Timestamp unit", tsaRoot)
			val stamperOfUnit = lab.certificate("Stamper of the unit", unit, timeStamping = true)
			val signedFirst = lab.signed(responder, stamperOfUnit, age = 3)
			val document = lab.withRevocationData(
				lab.signed(signer, stamperOfUnit, age = 3, document = signedFirst),
				listOf(goodList(root, 48), goodList(tsaRoot, 48), goodList(unit, 48)),
				listOf(answer(hours = 60)),
			)
			lab.published[lab.listPath(root)] = listOfRoot(hours = 12)

			listOf(stamperOfUnit, otherStamper).forEach { authority ->
				listOf(any, TrustedCertificateType.TSA).forEach { type ->
					val archived = lab.stampedByAnyone(document, authority, made = hoursAgo(50))
					lab.requests.clear()

					judgedFor(archived, signer, otherRoot to type).shouldPassWithTheAnswer()
					listRequests() shouldBe listOf(0, 0)
				}
			}
		}

	test("the list of the signer's authority is asked for when no accepted timestamp proves the answer older")
		.config(timeout = 4.minutes, blockingTest = true) {
			val tracked = lab.certificate("Tracked signer", issuing, ocspPath = "/nobody", listed = true)
			val document = lab.withRevocationData(
				signedAfterResponder(tracked),
				listOf(oldList, lab.revocationList(tsaRoot, age = 2)),
				listOf(answer(hours = 60, subject = tracked)),
			)
			val revoked = lab.certificate("Revoked stamper", otherRoot, timeStamping = true)
			lab.published[lab.listPath(otherRoot)] = lab.revocationList(otherRoot, 0, revoked to hoursAgo(6))
			lab.published[lab.listPath(root)] = listOfRoot(hours = 12)

			listOf(otherStamper to ca, silent to any, revoked to any).forEachIndexed { number, (authority, type) ->
				val archived = lab.stamped(document, authority, age = 1)
				lab.requests.clear()

				val signature = judgedFor(archived, tracked, otherRoot to type)

				withClue(number) {
					signature.indication shouldBe ValidationIndication.TOTAL_PASSED
					signature.revocations.map { it.method to it.accepted }
						.shouldContainExactlyInAnyOrder("CRL" to true, "OCSP" to false)
					listRequests() shouldBe listOf(1, 1)
				}
			}
			lab.requests.clear()
			judgedFor(lab.stamped(document, otherStamper, age = 1), tracked, otherRoot to any).shouldPassWithTheAnswer()
			listRequests() shouldBe listOf(1, 0)
		}

	test("a list in a signature and one that is a minute older than the answer hide nothing either")
		.config(timeout = 2.minutes, blockingTest = true) {
			val withList = pdfSignedAsPkcs7(responder, root.certificate, lab.blankPdf(), lists = listOf(oldList))
			val signedWithList = lab.stamped(withList, stamper, age = 3)
			val aMinuteAgo = Date(System.currentTimeMillis() - 1.minutes.inWholeMilliseconds)
			val freshList = TestPki(root.certificate, root.privateKey).buildCrl(aMinuteAgo, lab.day(30)).encoded
			val listOfTsa = lab.revocationList(tsaRoot, age = 2)

			listOf(
				lab.signed(lateRevoked, stamper, age = 3, document = signedWithList) to listOf(listOfTsa),
				signedAfterResponder(lateRevoked) to listOf(freshList, listOfTsa),
			).forEachIndexed { number, (signed, lists) ->
				val document = lab.withRevocationData(signed, lists, listOf(answer(subject = lateRevoked)))
				publishRevocations()
				lab.published[lab.listPath(root)] = lab.revocationList(root, 0, responder to Date())

				val signature = judgedFor(document, lateRevoked)

				withClue(number) {
					signature.shouldRestOnTheList()
					listRequests() shouldBe listOf(1, 1)
				}
			}
		}

	/** [document] extended by DSS to hold revocation data, with [verifier]. */
	fun extendedWith(verifier: CertificateVerifier, document: ByteArray): ByteArray = PAdESService(verifier).apply {
		setPdfObjFactory(PdfBoxNativeObjectFactory())
		setTspSource(mockk<TSPSource>())
	}.extendDocument(
		InMemoryDocument(document),
		PAdESSignatureParameters().apply { signatureLevel = SignatureLevel.PAdES_BASELINE_LT },
	).openStream().use { it.readBytes() }

	test("neither an extension nor the renewal check relies on a timestamp that the verdict does not accept")
		.config(timeout = 4.minutes, blockingTest = true) {
			val config = ResolvedConfig
				.resolve(GlobalConfig(validation = ValidationConfig(useEuLotl = false)), null, null).shouldBeRight()
			val telling = lab.withRevocationData(
				signedAfterResponder(),
				listOf(listOfRoot(hours = 24), lab.revocationList(tsaRoot, age = 2)),
				listOf(answer(hours = 60)),
			)

			(impostors.map { it to false } + (otherStamper to any to true)).forEachIndexed { number, (stamp, proves) ->
				val (owner, type) = stamp
				val trust = trusted.toList() + (otherRoot to type)
				val anchors = trust.map { (leaf, role) -> ResolvedTrustAnchor("", role, leaf.certificate.encoded) }
				val (verifier) = lab.factory.buildExtendCertificateVerifier(config, anchors)
				publishRevocations()
				extendedWith(verifier, lab.stampedByAnyone(hiding, owner, made = hoursAgo(50)))
				val asked = listRequests()
				val info = lab.archiving(*trust.toTypedArray())
					.getDocumentTimestampInfo(lab.stampedByAnyone(telling, owner, made = hoursAgo(50)), config)

				withClue(number) {
					asked shouldBe if (proves) listOf(0, 0) else listOf(1, 1)
					info.shouldBeRight().ltMaterialUsable shouldBe proves
				}
			}
		}

	test("signing and extending ask for newer data on a responder once and embed it")
		.config(timeout = 2.minutes, blockingTest = true) {
			val config = ResolvedConfig
				.resolve(GlobalConfig(validation = ValidationConfig(useEuLotl = false)), null, null).shouldBeRight()
			val anchors = trusted.map { (leaf, type) -> ResolvedTrustAnchor("", type, leaf.certificate.encoded) }

			listOf(
				lab.factory.buildSigningCertificateVerifier(config, anchors),
				lab.factory.buildExtendCertificateVerifier(config, anchors),
			).forEach { (verifier) ->
				publishRevocations()
				val extended = extendedWith(verifier, hiding)
				val asked = listRequests()
				listOf(root, issuing).forEach { lab.published.remove(lab.listPath(it)) }

				asked shouldBe listOf(1, 1)
				judgedFor(extended, lateRevoked).revocations.map { it.method to it.accepted }
					.shouldContainExactlyInAnyOrder("CRL" to true, "OCSP" to false)
			}
		}

	/** The warnings of certificates without a proven authority that [block] logs. */
	suspend fun warningsOfForgery(block: suspend () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger(ProvenAuthorities::class.java) as Logger
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		logger.addAppender(appender)
		try {
			block()
		} finally {
			logger.detachAppender(appender)
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	test("extending a document signed again calls no responder forged whose authority only the document holds")
		.config(timeout = 2.minutes, blockingTest = true) {
			val unit = lab.authority("Timestamp unit", tsaRoot)
			val stamperOfUnit = lab.certificate("Stamper of the unit", unit, timeStamping = true)
			val responderOfUnit = lab.certificate("Responder of the unit", unit, ocspSigning = true, noCheck = false)
			val signedFirst = lab.withRevocationData(
				lab.signed(lab.certificate("Plain signer", issuing), stamperOfUnit, age = 3),
				ocspResponses = listOf(answer(48, stamperOfUnit, unit, responderOfUnit)),
			)
			val document = lab.signed(lab.certificate("Second signer", issuing), document = signedFirst)

			LabRenewal(lab, { tempdir() }, *trustedForAll).of(document, stamper) {
				warningsOfForgery { extend().first.shouldBeRight() }.shouldBeEmpty()
			}
			lab.requests shouldContain lab.listPath(unit)
		}

	test("no signature is given up for good by an answer whose signer, or the renewed key above it, was revoked")
		.config(timeout = 4.minutes, blockingTest = true) {
			val renewed = lab.authority("Issuing CA", root)
			val ofRenewed = lab.certificate("Responder of the renewed key", renewed, ocspSigning = true)
			val late = lab.certificate("Late signer", issuing, ocspPath = "/late", until = hoursAgo(24))
			val document =
				lab.withRevocationData(lab.signed(late, stamper, age = 3), listOf(lab.revocationList(root, 2)))
			val saving = TestPki(issuing.certificate, issuing.privateKey).buildOcspResponse(
				late.certificate, CertificateStatus.GOOD, lab.day(0), lab.day(30), archiveCutoff = lab.day(-365),
			)

			listOf(
				answer(subject = late) to listOfRoot(hours = 24),
				lab.ocspResponse(late, issuing, ofRenewed, alongside = listOf(renewed)) to
					lab.revocationList(root, 0, renewed to hoursAgo(24)),
			).forEach { (refused, list) ->
				lab.published[lab.listPath(root)] = list
				lab.published["/late"] = refused

				LabRenewal(lab, { tempdir() }, *trustedForAll).of(document, stamper) {
					/** What the next run makes of the document. */
					suspend fun next() = renew().first.files.single().status

					repeat(2) {
						lab.requests.clear()
						next() shouldBe RenewFileStatus.Status.UNRECOVERABLE
						lab.requests shouldContain "/late"
					}
					lab.published["/late"] = saving
					next() shouldBe RenewFileStatus.Status.RENEWED
				}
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
