package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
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
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlin.text.RegexOption.DOT_MATCHES_ALL
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies on real documents that a timestamp the verdict refuses does not spare DSS the download of newer revocation
 * data. The documents are from nine days ago and hold the revocation lists of the day after. The list of the signer's
 * authority was published before one of the signers was revoked, so that signer passes when nothing newer is asked for.
 */
class DataBehindRefusedTimestampsTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	val root = lab.authority("Root")
	val issuing = lab.authority("Issuing CA", root)
	val unit = lab.authority("Timestamp CA", root)
	val signer = lab.certificate("Honest signer", issuing)
	val cheat = lab.certificate("Revoked signer", issuing)
	val stamper = lab.certificate("Stamper", unit, timeStamping = true)
	val revokedStamper = lab.certificate("Revoked stamper", unit, timeStamping = true)
	val expiredStamper = lab.certificate("Expired stamper", unit, timeStamping = true, until = lab.day(-2))
	val trusted = root to TrustedCertificateType.ANY

	/**
	 * What [leaf] signed nine days ago with a timestamp by the first of [stampers], with the lists of the day after,
	 * and sealed seven days ago by the others. An authority that has expired by now only makes document timestamps.
	 */
	fun document(leaf: TestPki.Leaf, vararg stampers: TestPki.Leaf): ByteArray {
		val lists = listOf(root, issuing, unit).map { lab.revocationList(it, 8) }
		val first = stampers.first()
		val signed = when (first) {
			expiredStamper -> lab.stampedByAnyone(lab.signed(leaf, age = 9), first, made = lab.day(-9))
			else -> lab.signed(leaf, first, age = 9)
		}
		return stampers.drop(1).fold(lab.withRevocationData(signed, lists)) { sealed, stamper ->
			lab.stampedByAnyone(sealed, stamper, made = lab.day(-7))
		}
	}

	/** How often the list of [issuer] was asked for. */
	fun asked(issuer: TestPki.Leaf): Int = lab.requests.count { it == lab.listPath(issuer) }

	/** The report on [document], under the policy file [policy] when given. */
	suspend fun judged(document: ByteArray, policy: String? = null): ValidationReport {
		lab.requests.clear()
		return lab.validate(document, trusted, policy = policy)
	}

	/** Check that the only signature passed, or that it did not because its certificate is known to be revoked. */
	fun ValidationReport.shouldPass(passes: Boolean) {
		val signature = signatures.single()
		(signature.indication == ValidationIndication.TOTAL_PASSED) shouldBe passes
		signature.revocations.any { it.revoked && it.accepted == true } shouldBe !passes
	}

	/** Whether each timestamp of this report passed. */
	fun ValidationReport.stamps(): List<Boolean> = (signatures.flatMap { it.timestamps } + timestamps)
		.map { it.indication == ValidationIndication.TOTAL_PASSED }

	beforeTest {
		lab.published[lab.listPath(root)] = lab.revocationList(root)
		lab.published[lab.listPath(issuing)] = lab.revocationList(issuing, 0, cheat to lab.day(-6))
		lab.published[lab.listPath(unit)] = lab.revocationList(unit, 0, revokedStamper to lab.day(-1))
	}

	/** DSS's own policy, but the keys the lab makes are too small for a timestamp. */
	val strongerKeys by lazy {
		val policy = DataBehindRefusedTimestampsTest::class.java.getResource("/policy/constraint.xml")!!.readText()
		val sizes =
			"""<Cryptographic Level="FAIL"><MiniPublicKeySize><Algo Size="4096">RSA</Algo></MiniPublicKeySize>"""
		tempfile(suffix = ".xml").apply {
			writeText(
				policy.replace(
					Regex("(<Timestamp>.*?<NotSelfSigned Level=\"WARN\" />\\s*)<Cryptographic />", DOT_MATCHES_ALL),
					"$1$sizes</Cryptographic>",
				),
			)
		}.path
	}

	listOf(1, 2, 3).forEach { count ->
		test("a revoked signer does not pass by $count timestamps of an authority that was revoked since")
			.config(timeout = 2.minutes, blockingTest = true) {
				val stampers = Array(count) { revokedStamper }
				val report = judged(document(cheat, *stampers))

				report.shouldPass(false)
				report.stamps() shouldBe List(count) { false }
				asked(issuing) shouldBe 1
				lab.rounds shouldBe 1

				judged(document(signer, *stampers)).shouldPass(true)
				asked(issuing) shouldBe 1
				lab.rounds shouldBe 1
			}
	}

	listOf("the certificate of its authority expired", "its key is too small").forEach { reason ->
		test("a revoked signer does not pass by a timestamp that the verdict refuses because $reason")
			.config(timeout = 4.minutes, blockingTest = true) {
				val (authority, policy) =
					if ("expired" in reason) expiredStamper to null else stamper to strongerKeys

				listOf(arrayOf(authority), arrayOf(authority, authority)).forEach { stampers ->
					listOf(cheat to false, signer to true).forEach { (leaf, passes) ->
						val report = judged(document(leaf, *stampers), policy)
						report.shouldPass(passes)
						report.stamps().shouldContainOnly(false)
						asked(issuing) shouldBe 1
						lab.rounds shouldBe 2
					}
				}
			}
	}

	test("an honest signature keeps its verdict when nothing newer can be had")
		.config(timeout = 4.minutes, blockingTest = true) {
			lab.published.remove(lab.listPath(issuing))
			val refused = listOf(revokedStamper to null, expiredStamper to null, stamper to strongerKeys)
			refused.forEach { (authority, policy) ->
				listOf(arrayOf(authority), arrayOf(authority, authority)).forEach { stampers ->
					val report = judged(document(signer, *stampers), policy)

					report.shouldPass(true)
					report.stamps().shouldContainOnly(false)
					lab.rounds shouldBe if (authority == revokedStamper) 1 else 2
				}
			}
			lab.published.remove(lab.listPath(unit))
			judged(document(signer, stamper)).shouldPass(true)
			lab.rounds shouldBeLessThanOrEqual 2
		}

	test("a document whose timestamps pass is validated once and asks for nothing about its signer")
		.config(timeout = 4.minutes, blockingTest = true) {
			listOf(
				arrayOf(stamper),
				arrayOf(stamper, stamper),
				arrayOf(revokedStamper, stamper),
				arrayOf(expiredStamper, stamper),
			).forEach { stampers ->
				withClue(stampers.map { it.certificate.subjectX500Principal }) {
					listOf(signer, cheat).forEach { leaf ->
						val report = judged(document(leaf, *stampers))

						report.signatures.single().indication shouldBe ValidationIndication.TOTAL_PASSED
						report.stamps().shouldContainOnly(true)
						asked(issuing) shouldBe 0
						lab.rounds shouldBe 1
					}
				}
			}
		}

	test("a timestamp that passes only by one the trust settings reject spares nothing either")
		.config(timeout = 2.minutes, blockingTest = true) {
			val distrusted = lab.authority("Authority for signers")
			val outsider = lab.certificate("Outsider", distrusted, timeStamping = true)
			val document = document(cheat, expiredStamper, outsider)
			lab.requests.clear()

			val report = lab.validate(document, trusted, distrusted to TrustedCertificateType.CA)

			report.shouldPass(false)
			asked(issuing) shouldBe 1
			lab.rounds shouldBeLessThanOrEqual 3
		}

	test("extending and signing ask for the signer's list when the authority of the timestamp was revoked").config(
		timeout = 4.minutes,
		blockingTest = true,
	) {
		val config = ResolvedConfig
			.resolve(GlobalConfig(validation = ValidationConfig(useEuLotl = false)), null, null).shouldBeRight()
		val anchors = listOf(ResolvedTrustAnchor("", trusted.second, root.certificate.encoded))
		val parameters = PAdESSignatureParameters().apply { signatureLevel = SignatureLevel.PAdES_BASELINE_LT }

		listOf(arrayOf(revokedStamper) to 1, arrayOf(revokedStamper, revokedStamper) to 1, arrayOf(stamper) to 0)
			.forEach { (stampers, requests) ->
				val document = document(cheat, *stampers)
				listOf(
					lab.factory.buildSigningCertificateVerifier(config, anchors),
					lab.factory.buildExtendCertificateVerifier(config, anchors),
				).forEach { (verifier) ->
					lab.requests.clear()
					PAdESService(verifier).apply {
						setPdfObjFactory(PdfBoxNativeObjectFactory())
						setTspSource(mockk<TSPSource>())
					}.extendDocument(InMemoryDocument(document), parameters)

					asked(issuing) shouldBe requests
				}
			}
	}
})
