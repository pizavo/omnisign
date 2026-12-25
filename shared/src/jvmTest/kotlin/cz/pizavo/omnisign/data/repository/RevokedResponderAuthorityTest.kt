package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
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
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.bouncycastle.asn1.x509.BasicConstraints
import java.security.KeyPair
import java.util.Date
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies on real documents that an OCSP answer counts for nothing when its signer may answer only by a renewed key
 * of the certificate's issuer, and the certificate of that key was revoked or had expired. The root revoked the key
 * three days ago, a day after the lists in the documents.
 */
class RevokedResponderAuthorityTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	val root = lab.authority("Root")
	val issuing = lab.authority("Issuing CA", root)
	val renewed = lab.authority("Issuing CA", root)
	val responder = lab.certificate("Responder", renewed, ocspSigning = true)
	val stamper = lab.certificate("Stamper", root, timeStamping = true)
	val signer = lab.certificate("Honest signer", issuing, ocspPath = "/nobody", listed = true)
	val cheat = lab.certificate("Revoked signer", issuing, ocspPath = "/nobody", listed = true)
	val trusted = root to TrustedCertificateType.ANY
	val revokedKey = renewed to lab.day(-3)
	val before = lab.revocationList(root, 4)

	/**
	 * What [leaf] signed six days ago, with [lists] and what [answerer] answered about it on the day [made], as it was
	 * on the day [asOf]. The answer brings the certificates of [authorities] along, by which the answerer may answer.
	 */
	fun document(
		leaf: TestPki.Leaf,
		answerer: TestPki.Leaf = responder,
		authorities: List<TestPki.Leaf> = listOf(renewed),
		lists: List<ByteArray> = listOf(before),
		made: Date = lab.day(-1),
		asOf: Date = made,
	): ByteArray = lab.withRevocationData(
		lab.signed(leaf, stamper, age = 6),
		lists,
		listOf(lab.ocspResponse(leaf, issuing, answerer, alongside = authorities, made = made, asOf = asOf)),
	)

	/** How often the list of [issuer] was asked for. */
	fun asked(issuer: TestPki.Leaf): Int = lab.requests.count { it == lab.listPath(issuer) }

	/** What the report says of the only signature of [document]. */
	suspend fun judged(
		document: ByteArray,
		vararg anchors: Pair<TestPki.Leaf, TrustedCertificateType> = arrayOf(trusted),
		online: Boolean = true,
	): SignatureValidationResult {
		lab.requests.clear()
		return lab.validate(document, *anchors, online = online).signatures.single()
	}

	/** The methods of the revocation data about this signature's certificate, each with whether it counts. */
	fun SignatureValidationResult.data(): List<Pair<String, Boolean?>> = revocations.map { it.method to it.accepted }

	/** Check that this signature passed by its OCSP answer alone, and that nobody asked for its issuer's list. */
	fun SignatureValidationResult.shouldRestOnTheAnswer() {
		data() shouldBe listOf("OCSP" to true)
		indication shouldBe ValidationIndication.TOTAL_PASSED
		asked(issuing) shouldBe 0
	}

	/** Check that the OCSP answer does not count, and that the list which was asked for decides instead. */
	fun SignatureValidationResult.shouldRestOnTheList(passed: Boolean) {
		data() shouldContainExactlyInAnyOrder listOf("CRL" to true, "OCSP" to false)
		(indication == ValidationIndication.TOTAL_PASSED) shouldBe passed
		asked(issuing) shouldBe 1
	}

	beforeTest {
		lab.published[lab.listPath(root)] = lab.revocationList(root, 0, revokedKey)
		lab.published[lab.listPath(issuing)] = lab.revocationList(issuing, 0, cheat to lab.day(-7))
	}

	test("an answer by a revoked key of the issuer counts for nothing, whatever its signer's certificate says")
		.config(timeout = 4.minutes, blockingTest = true) {
			val checked = lab.certificate("Checked responder", renewed, ocspSigning = true, noCheck = false)

			listOf(responder, checked, renewed).forEach { answerer ->
				withClue(answerer.certificate.subjectX500Principal) {
					judged(document(cheat, answerer)).shouldRestOnTheList(passed = false)
					asked(root) shouldBe 1
				}
			}
			judged(document(signer)).shouldRestOnTheList(passed = true)
		}

	test("a renewed key that the issuer itself vouched for and revoked counts for nothing either")
		.config(timeout = 2.minutes, blockingTest = true) {
			val rolledOver = lab.authority("Issuing CA", issuing)
			val answerer = lab.certificate("Responder", rolledOver, ocspSigning = true)
			lab.published[lab.listPath(issuing)] =
				lab.revocationList(issuing, 0, cheat to lab.day(-7), rolledOver to lab.day(-3))

			judged(document(cheat, answerer, listOf(rolledOver))).shouldRestOnTheList(passed = false)
		}

	test("an answer that a timestamp proves to be from before the revocation still counts")
		.config(timeout = 2.minutes, blockingTest = true) {
			/** The document of [signer] with an archive timestamp from the day [made]. */
			fun archived(made: Int) =
				lab.stampedByAnyone(document(signer, made = lab.day(-5)), stamper, made = lab.day(made))

			judged(archived(-4)).shouldRestOnTheAnswer()
			judged(archived(-2)).shouldRestOnTheList(passed = true)
		}

	/** A certificate of the issuer's for its renewed [key] that expires on the day [until]. */
	fun keyUntil(until: Int, key: KeyPair = lab.newKey()): TestPki.Leaf =
		lab.certificate(
			"Issuing CA",
			root,
			BasicConstraints(true),
			lab.authorityUsage,
			until = lab.day(until),
			key = key,
		)

	test("a renewed key whose certificate expired vouches only for an answer that is proven to be from before that")
		.config(timeout = 4.minutes, blockingTest = true) {
			val expired = keyUntil(-2)
			val answerer = lab.certificate("Late responder", expired, ocspSigning = true)

			listOf(-1, -3).forEach { made ->
				withClue(made) {
					judged(document(cheat, answerer, listOf(expired), made = lab.day(made)))
						.shouldRestOnTheList(passed = false)
				}
			}

			val archived = document(signer, answerer, listOf(expired), made = lab.day(-5))
			judged(lab.stampedByAnyone(archived, stamper, made = lab.day(-3))).shouldRestOnTheAnswer()
			judged(lab.stampedByAnyone(archived, stamper, made = lab.day(-1))).shouldRestOnTheList(passed = true)
		}

	listOf("in the document" to true, "left out" to false).forEach { (where, isIncluded) ->
		test("a revoked key does not vouch by an older certificate that expired, with the revoked one $where")
			.config(timeout = 2.minutes, blockingTest = true) {
				val predecessor = keyUntil(-30)
				val current = lab.authority("Issuing CA", root, lab.keyOf(predecessor))
				val answerer = lab.certificate("Thief's responder", current, ocspSigning = true)
				val authorities = listOfNotNull(predecessor, current.takeIf { isIncluded })
				lab.published[lab.listPath(root)] = lab.revocationList(root, 0, current to lab.day(-10))
				val lists = listOf(lab.revocationList(root, 12))

				judged(document(cheat, answerer, authorities, lists, made = lab.day(-40), asOf = lab.day(-1)))
					.shouldRestOnTheList(passed = false)
			}
	}

	test("a renewed key goes on vouching while one of its certificates is good")
		.config(timeout = 2.minutes, blockingTest = true) {
			val predecessor = keyUntil(-30)
			val current = lab.authority("Issuing CA", root, lab.keyOf(predecessor))
			val answerer = lab.certificate("Honest responder", current, ocspSigning = true)

			judged(document(signer, answerer, listOf(predecessor, current))).shouldRestOnTheAnswer()
		}

	test("a key that is good or trusted itself still counts, and so does a responder of a trusted authority")
		.config(timeout = 2.minutes, blockingTest = true) {
			listOf(before, lab.revocationList(root, 0, revokedKey)).forEach { list ->
				judged(document(signer, lists = listOf(list)), trusted, renewed to TrustedCertificateType.CA)
					.shouldRestOnTheAnswer()
			}

			val upper = lab.certificate("Upper responder", root, ocspSigning = true)
			judged(document(signer, upper, listOf(root))).shouldRestOnTheAnswer()

			lab.published[lab.listPath(root)] = lab.revocationList(root)
			judged(document(signer)).shouldRestOnTheAnswer()
			asked(root) shouldBe 1
		}

	test("without newer data what the document holds decides, and an answer counts when nothing is known of the key")
		.config(timeout = 4.minutes, blockingTest = true) {
			val telling = lab.revocationList(root, 0, revokedKey)
			val rolledOver = lab.authority("Issuing CA", issuing)
			val answerer = lab.certificate("Responder", rolledOver, ocspSigning = true)

			judged(document(signer), online = false).shouldRestOnTheAnswer()
			judged(document(signer, lists = listOf(telling)), online = false).data() shouldBe listOf("OCSP" to false)
			lab.requests.shouldBeEmpty()

			lab.published.remove(lab.listPath(root))
			lab.published.remove(lab.listPath(issuing))
			judged(document(signer)).data() shouldBe listOf("OCSP" to true)
			judged(document(signer, lists = listOf(telling))).data() shouldBe listOf("OCSP" to false)
			judged(document(signer, answerer, listOf(rolledOver))).run {
				data() shouldBe listOf("OCSP" to true)
				indication shouldBe ValidationIndication.TOTAL_PASSED
			}
		}

	test("extending, signing and the renewal check go by the same rule").config(
		timeout = 4.minutes,
		blockingTest = true,
	) {
		val config = ResolvedConfig
			.resolve(GlobalConfig(validation = ValidationConfig(useEuLotl = false)), null, null).shouldBeRight()
		val anchors = listOf(ResolvedTrustAnchor("", trusted.second, root.certificate.encoded))
		val parameters = PAdESSignatureParameters().apply { signatureLevel = SignatureLevel.PAdES_BASELINE_LT }

		val expired = keyUntil(-2)
		val late = lab.certificate("Late responder", expired, ocspSigning = true)
		val good = lab.revocationList(root)

		listOf(
			Triple(responder, renewed, good) to 0,
			Triple(responder, renewed, lab.revocationList(root, 0, revokedKey)) to 1,
			Triple(late, expired, good) to 1,
		).forEach { (answer, requests) ->
			val (answerer, key, list) = answer
			lab.published[lab.listPath(root)] = list
			listOf(
				lab.factory.buildSigningCertificateVerifier(config, anchors),
				lab.factory.buildExtendCertificateVerifier(config, anchors),
			).forEach { (verifier) ->
				lab.requests.clear()
				PAdESService(verifier).apply {
					setPdfObjFactory(PdfBoxNativeObjectFactory())
					setTspSource(mockk<TSPSource>())
				}.extendDocument(InMemoryDocument(document(cheat, answerer, listOf(key))), parameters)

				asked(issuing) shouldBe requests
			}

			val document = document(signer, answerer, listOf(key), listOf(list))
			lab.archiving(trusted).getDocumentTimestampInfo(document, config)
				.shouldBeRight().ltMaterialUsable shouldBe (requests == 0)
		}
	}
})
