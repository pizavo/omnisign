package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.ANY
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus.Status
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication.TOTAL_PASSED
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that a signature that never had a timestamp and whose certificate has expired costs no other signature of
 * its document the protection it has or may still get.
 *
 * No timestamp can prove any more when such a signature was made, and DSS adds none to its document, as it extends
 * every signature or none. Whoever adds a signature to an archived document, and lets its certificate expire, would
 * end the renewal of the archive timestamp in it. So a renewal reports that signature as lost, once, and goes on
 * without it. A document in which no other signature is left to save is reported as past its deadline as before.
 */
class StrandedSignatureRenewalTest : FunSpec({

	timeout = 3.minutes.inWholeMilliseconds

	val lab = autoClose(RevocationLab { tempdir() })
	val signers = lab.authority("Signer CA")
	val servers = lab.authority("Timestamp CA")
	val trusted = arrayOf(signers to ANY, servers to ANY)
	val server = lab.certificate("Timestamp Server", servers, timeStamping = true)

	/** A timestamp server whose certificate ends so soon that its archive timestamps are due at once. */
	val ending = lab.certificate("Ending Timestamp Server", servers, timeStamping = true, until = lab.day(20))
	val first = lab.certificate("A First", signers)
	val expired = lab.certificate("B Expired", signers, until = lab.day(-2))
	val renewal = LabRenewal(lab, { tempdir() }, *trusted)

	val timestamped by lazy { lab.signed(first, server, age = 5) }

	/** The timestamped document with revocation lists that are [age] days old. */
	fun withLists(age: Int): ByteArray =
		lab.withRevocationData(timestamped, listOf(signers, servers).map { lab.revocationList(it, age) })

	/** This document once the signer whose certificate has expired has signed it too, without a timestamp. */
	fun ByteArray.signedInVain(): ByteArray = lab.signed(expired, document = this)

	/** The signers of [document] whose signatures are valid and archived. */
	suspend fun archived(document: ByteArray) = lab.validate(document, *trusted, online = false).signatures
		.filter { it.indication == TOTAL_PASSED && it.signatureLevel == "PAdES-BASELINE-LTA" }.map { it.signedBy }

	val unproven = "no timestamp that counts proves that it was made before: it has none,"
	listOf(
		Triple("an archive timestamp that is due", unproven) { lab.stamped(withLists(age = 1), ending, age = 1) },
		Triple("a signature with revocation data", unproven) { withLists(age = 1) },
		Triple("a signature with a timestamp", "before revocation data that counts for it was embedded") {
			timestamped
		},
	).forEach { (what, cause, document) ->
		test("$what is renewed beside an expired signature that never had a timestamp") {
			renewal.of(document().signedInVain(), server) {
				val (renewed, asked) = renew()
				val bytes = file.readBytes()
				val (again, askedAgain) = renew()

				val row = renewed.files.single()
				withClue(row) { row.status shouldBe Status.RENEWED }
				renewed.newlyLostSignatures shouldBe 1
				row.warnings.single { "contract.pdf: the signature of B Expired can" in it } shouldContain cause
				asked shouldBe 2
				archived(bytes) shouldBe listOf("A First")

				withClue(again) { again.files.single().status shouldBe Status.SKIPPED }
				again.newlyLostSignatures shouldBe 0
				again.files.single().warnings.shouldBeEmpty()
				askedAgain shouldBe 0
				file.readBytes() shouldBe bytes
			}
		}
	}

	test("a document whose archive timestamp is not due yet is left alone, and its lost signature reported once") {
		val document = lab.stamped(withLists(age = 1), server, age = 1).signedInVain()

		renewal.of(document, server) {
			val judged = assess()
			judged.need shouldBe RenewalNeed.NOT_NEEDED
			judged.lostSignatures.map { it.signer to it.isUnproven } shouldBe listOf("B Expired" to true)

			val runs = List(2) { renew() }
			runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
				List(2) { Status.SKIPPED to 0 }
			runs.map { (result, _) -> result.newlyLostSignatures } shouldBe listOf(1, 0)
			file.readBytes() shouldBe document
		}
	}

	test("old revocation data is replaced and sealed in one step beside an expired signature without a timestamp") {
		renewal.of(withLists(age = 9).signedInVain(), server) {
			val judged = assess()
			judged.reason shouldBe RenewalReason.LT_REFRESH_NEEDED
			judged.sealsRefresh shouldBe true

			val (result, asked) = renew()

			val row = result.files.single()
			withClue(row) { row.status to row.reason shouldBe (Status.RENEWED to RenewalReason.LT_NOT_SEALED) }
			asked shouldBe 2
			archived(file.readBytes()) shouldBe listOf("A First")
			renew().let { (next, more) -> next.files.single().status to more } shouldBe (Status.SKIPPED to 0)
		}
	}

	test("a document whose signatures all expired without a timestamp is past its deadline, which costs none") {
		val too = lab.certificate("C Expired too", signers, until = lab.day(-3))

		listOf(
			lab.signed(expired) to listOf("B Expired"),
			lab.signed(too, document = lab.signed(expired)) to listOf("B Expired", "C Expired too"),
		).forEach { (document, names) ->
			renewal.of(document, server) {
				val judged = assess()
				judged.need to judged.reason shouldBe (RenewalNeed.UNRECOVERABLE to RenewalReason.BELOW_LT)
				judged.expiredSigners shouldBe names
				judged.lostSignatures.shouldBeEmpty()

				List(2) { renew() }.map { (result, asked) -> result.files.single().status to asked } shouldBe
					List(2) { Status.UNRECOVERABLE to 0 }
				file.readBytes() shouldBe document
			}
		}
	}

	test("nothing is given up where the configuration allows expired certificates") {
		renewal.of(withLists(age = 1).signedInVain(), server, allowsExpired = true) {
			assess().lostSignatures.shouldBeEmpty()
			val (result, asked) = renew()

			result.files.single().status to asked shouldBe (Status.RENEWED to 2)
			lab.validate(file.readBytes(), *trusted, online = false).signatures.map { it.signatureLevel } shouldBe
				List(2) { "PAdES-BASELINE-LTA" }
		}
	}

	test("an extension that a user asks for is refused for the sake of such a signature as before") {
		lab.archiving(*trusted).extendDocument(
			ArchivingParameters(timestamped.signedInVain(), "contract.pdf", PADES_BASELINE_LTA),
		).shouldBeLeft()
	}
})
