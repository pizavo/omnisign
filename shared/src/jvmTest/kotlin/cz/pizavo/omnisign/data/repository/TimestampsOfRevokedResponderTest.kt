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
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk
import java.util.Date
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies on real documents what an archive timestamp proves when an OCSP responder that was revoked since had
 * answered for its authority as well as for the signer. It still proves that these answers are older than the
 * revocation while newer data says that the authority is good, and nothing when only the responder says so.
 */
class TimestampsOfRevokedResponderTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	val root = lab.authority("Root")
	val issuing = lab.authority("Issuing CA", root)
	val unit = lab.authority("Timestamp CA", root)
	val responder = lab.certificate("Responder", root, ocspSigning = true, noCheck = false, listed = true)
	val signer = lab.certificate("Honest signer", issuing, ocspPath = "/nobody", listed = true)
	val cheat = lab.certificate("Revoked signer", issuing, ocspPath = "/nobody", listed = true)
	val stamper = lab.certificate("Stamper", unit, timeStamping = true, ocspPath = "/nobody", listed = true)
	val unlisted = lab.certificate("Unlisted stamper", unit, timeStamping = true, ocspPath = "/nobody")
	val trusted = root to TrustedCertificateType.ANY

	/** The time [hours] hours ago. */
	fun hoursAgo(hours: Int) = Date(System.currentTimeMillis() - hours.hours.inWholeMilliseconds)

	/** The list of [issuer] from [hours] hours ago that names the [revoked] certificates. */
	fun list(issuer: TestPki.Leaf, hours: Int, vararg revoked: Pair<TestPki.Leaf, Date>): ByteArray =
		TestPki(issuer.certificate, issuer.privateKey).buildCrl(
			hoursAgo(hours),
			lab.day(30),
			expiredCertsOnCRL = lab.day(-365),
			revoked = revoked.associate { (leaf, date) -> leaf.certificate.serialNumber to date },
		).encoded

	/** What [answerer] answered [hours] hours ago about [subject], which [issuer] issued. */
	fun answer(subject: TestPki.Leaf, issuer: TestPki.Leaf, hours: Int, answerer: TestPki.Leaf = responder): ByteArray =
		lab.ocspResponse(subject, issuer, answerer, made = hoursAgo(hours), asOf = hoursAgo(hours))

	/**
	 * What [leaf] signed five days ago, sealed three days ago by [authority] with [lists] and the answers about both
	 * certificates, which the responder gave [hours] hours ago.
	 */
	fun archived(
		leaf: TestPki.Leaf,
		authority: TestPki.Leaf,
		vararg lists: ByteArray = arrayOf(list(root, hours = 97)),
		hours: Int = 96,
	): ByteArray {
		val answers = listOf(answer(leaf, issuing, hours), answer(authority, unit, hours))
		val document = lab.withRevocationData(lab.signed(leaf, authority, age = 5), lists.toList(), answers)
		return lab.stampedByAnyone(document, authority, made = hoursAgo(72))
	}

	/** How often the list of [issuer] was asked for. */
	fun asked(issuer: TestPki.Leaf): Int = lab.requests.count { it == lab.listPath(issuer) }

	/** What the report says of the only signature of [document]. */
	suspend fun judged(document: ByteArray, online: Boolean = true): SignatureValidationResult =
		lab.validate(document, trusted, online = online).signatures.single()

	/** The methods of the revocation data about this signature's certificate, each with whether it counts. */
	fun SignatureValidationResult.data(): List<Pair<String, Boolean?>> = revocations.map { it.method to it.accepted }

	/** Check that this signature did not pass, because a list says that its certificate was revoked. */
	fun SignatureValidationResult.shouldRestOnTheList() {
		indication shouldNotBe ValidationIndication.TOTAL_PASSED
		revocations.map { Triple(it.method, it.revoked, it.accepted) } shouldContainExactlyInAnyOrder
			listOf(Triple("CRL", true, true), Triple("OCSP", false, false))
	}

	beforeTest {
		lab.published[lab.listPath(root)] = list(root, hours = 0, responder to hoursAgo(12))
		lab.published[lab.listPath(issuing)] = list(issuing, hours = 0, cheat to lab.day(-6))
		lab.published[lab.listPath(unit)] = list(unit, hours = 0)
		lab.requests.clear()
	}

	test("a timestamp proves the age of the answers while a list says that its authority is good")
		.config(timeout = 2.minutes, blockingTest = true) {
			val signature = judged(archived(signer, stamper))

			signature.indication shouldBe ValidationIndication.TOTAL_PASSED
			signature.data() shouldBe listOf("OCSP" to true)
			asked(issuing) shouldBe 0
			asked(unit) shouldBe 1
			lab.rounds shouldBe 1
		}

	test("the signer's list is asked for when only the responder says that the timestamp's authority is good")
		.config(timeout = 2.minutes, blockingTest = true) {
			judged(archived(cheat, unlisted)).shouldRestOnTheList()
			asked(issuing) shouldBe 1

			lab.requests.clear()
			val signature = judged(archived(signer, unlisted))
			signature.indication shouldBe ValidationIndication.TOTAL_PASSED
			signature.data() shouldContainExactlyInAnyOrder listOf("CRL" to true, "OCSP" to false)
			asked(issuing) shouldBe 1
		}

	test("an old list does not hide that the authority of the timestamp was revoked as well")
		.config(timeout = 2.minutes, blockingTest = true) {
			lab.published[lab.listPath(unit)] = list(unit, hours = 0, stamper to hoursAgo(24))
			val document = archived(cheat, stamper, list(root, hours = 97), list(unit, hours = 70), hours = -1)

			judged(document).shouldRestOnTheList()
			asked(issuing) shouldBe 1
			asked(unit) shouldBe 1

			lab.published.remove(lab.listPath(unit))
			judged(document).shouldRestOnTheList()
		}

	test("timestamps that depend on each other are judged from the last one, and the document only once")
		.config(timeout = 4.minutes, blockingTest = true) {
			val times = listOf(100, 80, 60)
			val revokedSince = listOf(90, 70, 12)
			val responders = List(3) {
				lab.certificate("Responder $it", root, ocspSigning = true, noCheck = false, listed = true)
			}
			val units = List(2) { lab.authority("Timestamp CA $it", root) } + unit
			val stampers = units.dropLast(1).map {
				lab.certificate("Stamper", it, timeStamping = true, ocspPath = "/nobody")
			}
			lab.published[lab.listPath(root)] =
				list(root, 0, *responders.zip(revokedSince) { by, hours -> by to hoursAgo(hours) }.toTypedArray())

			/** Signed by [leaf], and sealed three times, the last time by [last]. */
			fun sealedThrice(leaf: TestPki.Leaf, last: TestPki.Leaf): ByteArray {
				val owners = stampers + last
				val signed = owners.fold(lab.blankPdf()) { document, owner ->
					lab.signed(if (owner == owners.first()) leaf else signer, owner, age = 5, document = document)
				}
				val answers = listOf(answer(leaf, issuing, 110, responders[0])) + owners.indices.map {
					answer(owners[it], units[it], 110, responders[minOf(it + 1, responders.lastIndex)])
				}
				val document = lab.withRevocationData(signed, listOf(list(root, hours = 111)), answers)
				return owners.zip(times).fold(document) { sealed, (owner, hours) ->
					lab.stampedByAnyone(sealed, owner, made = hoursAgo(hours))
				}
			}

			/** What the report says of the first signature when [leaf] made it, and [last] the last timestamp. */
			suspend fun judgedUntil(last: TestPki.Leaf, leaf: TestPki.Leaf): SignatureValidationResult =
				lab.validate(sealedThrice(leaf, last), trusted).signatures.first()

			val proven = judgedUntil(stamper, signer)
			proven.data() shouldContainExactlyInAnyOrder listOf("CRL" to true, "OCSP" to true)
			proven.indication shouldBe ValidationIndication.TOTAL_PASSED
			lab.rounds shouldBe 1

			judgedUntil(unlisted, cheat).shouldRestOnTheList()
			lab.rounds shouldBe 1
		}

	test("a timestamp proves nothing when only one that the trust policy rejects vouches for it")
		.config(timeout = 2.minutes, blockingTest = true) {
			val personal = lab.authority("Personal CA")
			val outsider = lab.certificate("Personal stamper", personal, timeStamping = true)
			lab.published[lab.listPath(root)] = list(root, hours = 0, responder to hoursAgo(60))
			lab.published[lab.listPath(unit)] = list(unit, hours = 0, stamper to hoursAgo(24))
			lab.published.remove(lab.listPath(issuing))
			val signed = lab.withRevocationData(
				lab.signed(cheat, stamper, age = 5),
				listOf(list(root, hours = 97), list(unit, hours = 97)),
				listOf(answer(cheat, issuing, hours = 96)),
			)
			val document = listOf(stamper to 72, outsider to 48).fold(signed) { sealed, (authority, hours) ->
				lab.stampedByAnyone(sealed, authority, made = hoursAgo(hours))
			}

			/** What the report says of the signature when the authority of the last timestamp is trusted as [type]. */
			suspend fun judgedWith(type: TrustedCertificateType): SignatureValidationResult =
				lab.validate(document, trusted, personal to type).signatures.single()

			val proven = judgedWith(TrustedCertificateType.ANY)
			proven.data() shouldBe listOf("OCSP" to true)
			proven.indication shouldBe ValidationIndication.TOTAL_PASSED

			val signature = judgedWith(TrustedCertificateType.CA)
			signature.data() shouldBe listOf("OCSP" to false)
			signature.indication shouldBe ValidationIndication.INDETERMINATE
		}

	test("extending, signing and the renewal check go by the same rule").config(
		timeout = 4.minutes,
		blockingTest = true,
	) {
		val config = ResolvedConfig
			.resolve(GlobalConfig(validation = ValidationConfig(useEuLotl = false)), null, null).shouldBeRight()
		val anchors = listOf(ResolvedTrustAnchor("", trusted.second, root.certificate.encoded))
		val parameters = PAdESSignatureParameters().apply { signatureLevel = SignatureLevel.PAdES_BASELINE_LT }

		listOf(stamper to 0, unlisted to 1).forEach { (authority, requests) ->
			listOf(
				lab.factory.buildSigningCertificateVerifier(config, anchors),
				lab.factory.buildExtendCertificateVerifier(config, anchors),
			).forEach { (verifier) ->
				lab.requests.clear()
				PAdESService(verifier).apply {
					setPdfObjFactory(PdfBoxNativeObjectFactory())
					setTspSource(mockk<TSPSource>())
				}.extendDocument(InMemoryDocument(archived(cheat, authority)), parameters)

				asked(issuing) shouldBe requests
			}
		}

		val telling = list(root, hours = 0, responder to hoursAgo(12))
		listOf(listOf(telling, list(unit, hours = 71)) to true, listOf(telling) to false).forEach { (lists, usable) ->
			val document = archived(signer, stamper, *lists.toTypedArray())
			lab.archiving(trusted).getDocumentTimestampInfo(document, config).shouldBeRight()
				.ltMaterialUsable shouldBe usable
		}
	}

	test("nothing is asked for when revocation is not checked online")
		.config(timeout = 2.minutes, blockingTest = true) {
			val telling = list(root, hours = 0, responder to hoursAgo(12))

			judged(archived(signer, stamper), online = false).data() shouldBe listOf("OCSP" to true)
			judged(archived(signer, stamper, telling, list(unit, hours = 71)), online = false).data() shouldBe
				listOf("OCSP" to true)
			judged(archived(signer, stamper, telling), online = false).data() shouldBe listOf("OCSP" to false)
			lab.requests.shouldBeEmpty()
			lab.comparedAnswers shouldBeGreaterThan 0
		}
})
