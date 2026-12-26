package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.ANY
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus.Status
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication.TOTAL_PASSED
import cz.pizavo.omnisign.e2e.TestPki
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that a renewal asks for no timestamp for a document it would not keep, run after run, and that it says what
 * the document waits for.
 *
 * What a later run may obtain ends the renewal with an error that names the signer. What it cannot, because a
 * certificate leads to nothing that is trusted, does not hold the other signatures up. Every run here starts from the
 * files that the one before left, as those of a scheduled renewal do, and [LabRenewal] checks that none of them leaves
 * anything of the timestamps with which it only tried an extension.
 */
class UnkeptRenewalTest : FunSpec({

	timeout = 4.minutes.inWholeMilliseconds

	val lab = autoClose(RevocationLab { tempdir() })
	val signers = lab.authority("Signer CA")
	val servers = lab.authority("Timestamp CA")
	val others = lab.authority("Other Timestamp CA")
	val strangers = lab.authority("Strange CA")
	val hiding = lab.authority("Hiding CA")
	val trusted = arrayOf(signers to ANY, servers to ANY, others to ANY, hiding to ANY)
	val server = lab.certificate("Timestamp Server", servers, timeStamping = true)
	val other = lab.certificate("Other Timestamp Server", others, timeStamping = true)
	val strange = lab.certificate("Strange Timestamp Server", strangers, timeStamping = true)
	val ending = lab.certificate("Ending Timestamp Server", others, timeStamping = true, until = lab.day(20))
	val first = lab.certificate("A First", signers)
	val second = lab.certificate("B Second", signers)
	val hidden = lab.certificate("H Hidden", hiding)
	val stranger = lab.certificate("S Stranger", strangers)
	val expired = lab.certificate("E Expired", signers, until = lab.day(-2))
	val renewal = LabRenewal(lab, { tempdir() }, *trusted)
	val published = lab.published.toMap()

	beforeTest { lab.published.putAll(published) }

	val timestamped by lazy { lab.signed(first, server, age = 5) }
	val withData by lazy {
		lab.withRevocationData(timestamped, listOf(signers, servers).map { lab.revocationList(it, age = 1) })
	}

	/** The signed document whose archive timestamp ends so soon that the next run is to renew it. */
	val due by lazy { lab.stamped(withData, ending, age = 1) }

	/** Take the revocation list of [authority] away, or give it back. */
	fun publish(authority: TestPki.Leaf, isThere: Boolean) {
		val path = lab.listPath(authority)
		if (isThere) lab.published[path] = published.getValue(path) else lab.published.remove(path)
	}

	/** The signers of [document] whose signatures are valid and archived when [also] is trusted too. */
	suspend fun archived(document: ByteArray, vararg also: TestPki.Leaf): List<String> =
		lab.validate(document, *trusted, *also.map { it to ANY }.toTypedArray(), online = false).signatures
			.filter { it.indication == TOTAL_PASSED && it.signatureLevel == "PAdES-BASELINE-LTA" }
			.map { it.signedBy }

	/**
	 * Have two runs report the document as an error that says each of [texts] and names nobody as lost but [lost], and
	 * ask for no timestamp after the first [paid] ones.
	 */
	suspend fun LabRenewal.Course.waits(vararg texts: String, lost: Int = 0, paid: Int = 0) {
		val document = file.readBytes()
		val runs = List(2) { renew() }
		val rows = runs.map { (result, _) -> result.files.first() }
		withClue(rows) {
			rows.map { it.status } shouldBe List(2) { Status.ERROR }
			texts.forEach { text -> rows.last().message.shouldNotBeNull() shouldContain text }
			runs.map { (_, asked) -> asked } shouldBe listOf(paid, 0)
			runs.map { (result, _) -> result.newlyLostSignatures } shouldBe listOf(lost, 0)
		}
		file.readBytes() shouldBe document
	}

	/** Have the next run renew the document with [asks] timestamps, and the one after it find nothing to do. */
	suspend fun LabRenewal.Course.isRenewed(asks: Int, lost: Int = 0): List<String> {
		val (result, asked) = renew()
		val row = result.files.first()
		withClue(row) { row.status shouldBe Status.RENEWED }
		asked shouldBe asks
		result.newlyLostSignatures shouldBe lost
		val (next, more) = renew()
		withClue(next) { next.files.first().status to more shouldBe (Status.SKIPPED to 0) }
		next.newlyLostSignatures shouldBe 0
		next.files.first().warnings.shouldBeEmpty()
		return row.warnings
	}

	test("a signature whose timestamp cannot be checked at the moment is named, and archived once it can be") {
		renewal.of(lab.signed(first, document = lab.signed(second, other, age = 5)), server) {
			publish(others, isThere = false)

			waits("The revocation data that the signature of B Second needs", "for that of a timestamp on it")

			publish(others, isThere = true)
			isRenewed(asks = 2)
			archived(file.readBytes()) shouldContainExactlyInAnyOrder listOf("A First", "B Second")
		}
	}

	listOf(
		Triple("without a timestamp beside one to archive", 2) { lab.signed(stranger, document = timestamped) },
		Triple("with a timestamp beside one to archive", 1) {
			lab.signed(stranger, server, age = 5, document = timestamped)
		},
		Triple("beside an archive timestamp that is due", 2) { lab.signed(stranger, document = due) },
	).forEach { (what, asks, document) ->
		test("a signature that leads to nothing trusted holds no other up: $what") {
			renewal.of(document(), server) {
				val warnings = isRenewed(asks, lost = 1)

				warnings.single { "contract.pdf: the signature of S Stranger cannot be preserved" in it } shouldContain
					"leads to no trusted certificate"
				archived(file.readBytes()) shouldBe listOf("A First")

				LabRenewal(lab, { tempdir() }, *trusted, strangers to ANY).of(file.readBytes(), server) {
					assess().lostSignatures.shouldBeEmpty()
					isRenewed(asks = 1)
					archived(file.readBytes(), strangers) shouldContainExactlyInAnyOrder listOf("A First", "S Stranger")
				}
			}
		}
	}

	test("an archived document that is not due stays as it is beside such a signature, which is reported once") {
		renewal.of(lab.signed(stranger, document = lab.stamped(withData, server, age = 1)), server) {
			val runs = List(2) { renew() }

			runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
				List(2) { Status.SKIPPED to 0 }
			runs.map { (result, _) -> result.newlyLostSignatures } shouldBe listOf(1, 0)
			assess().lostSignatures.single().let { listOf(it.isUntrusted, it.isBroken, it.isUnproven) } shouldBe
				listOf(true, false, false)
		}
	}

	test("a signature timestamped by a server that is not trusted holds no other up either") {
		renewal.of(lab.signed(second, server, age = 4, document = lab.signed(first, strange, age = 5)), server) {
			isRenewed(asks = 1, lost = 1).single { "the signature of A First" in it } shouldContain
				"its certificate, or that of a server that timestamped it"
			archived(file.readBytes()) shouldBe listOf("B Second")
		}
	}

	test("a signature is not lost for good while a certificate between it and the trusted one cannot be downloaded") {
		val between = lab.authority("Issuing CA", signers)
		val remote = lab.withoutIssuers(lab.certificate("R Remote", between, issuerPath = "/issuing.crt"))
		renewal.of(lab.signed(remote, document = timestamped), server) {
			isRenewed(asks = 2, lost = 1).single { "the signature of R Remote" in it } shouldContain
				"once a certificate missing in between can be downloaded"

			lab.published["/issuing.crt"] = between.certificate.encoded
			isRenewed(asks = 1)
			archived(file.readBytes()) shouldContainExactlyInAnyOrder listOf("A First", "R Remote")
		}
	}

	test("a signature that leads to nothing trusted is an error when no other is left, and archived once it does") {
		listOf(lab.signed(stranger) to 2, lab.signed(stranger, server, age = 5) to 1).forEach { (document, asks) ->
			renewal.of(document, server) {
				waits("The signature of S Stranger cannot be archived", "leads to no trusted certificate")
			}
			LabRenewal(lab, { tempdir() }, *trusted, strangers to ANY).of(document, server) {
				isRenewed(asks)
				archived(file.readBytes(), strangers) shouldBe listOf("S Stranger")
			}
		}
	}

	test("nobody is given up for want of trust while a trusted list could not be loaded") {
		val absent = File(tempdir(), "absent.xml").toURI().toString()
		renewal.of(lab.signed(stranger, document = timestamped), server, trustedList = absent) {
			assess().lostSignatures.shouldBeEmpty()
			waits("The signature of S Stranger cannot be archived", "check that the list could be loaded")
		}
	}

	test("a self-signed certificate needs no revocation data, so its signature is archived with the others") {
		val lone = lab.certificate("L Lone", listed = false)
		renewal.of(lab.signed(lone, document = timestamped), server) {
			assess().lostSignatures.shouldBeEmpty()
			isRenewed(asks = 2)
		}
	}

	test("an expired signature is not reported as lost while its timestamp may be checked again") {
		renewal.of(lab.signed(stranger, document = lab.signed(expired, other, age = 5)), server) {
			publish(others, isThere = false)
			assess().lostSignatures.map { it.signer } shouldBe listOf("S Stranger")
			waits(lost = 1)

			publish(others, isThere = true)
			isRenewed(asks = 2)
			archived(file.readBytes()) shouldBe listOf("E Expired")
		}
	}

	test("an archive timestamp that is due waits for the data of the one before, as another would take it away") {
		renewal.of(due, server) {
			publish(others, isThere = false)
			waits("The revocation data that the signature of A First needs")

			publish(others, isThere = true)
			isRenewed(asks = 1)
			archived(file.readBytes()) shouldBe listOf("A First")
		}
	}

	test("an archive timestamp that is due is renewed, whatever is missing for a signature that came later") {
		listOf(lab.signed(hidden, document = due) to 2, lab.signed(hidden, server, age = 4, document = due) to 1)
			.forEach { (document, asks) ->
				renewal.of(document, server) {
					publish(hiding, isThere = false)
					val (result, asked) = renew()
					val row = result.files.single()
					withClue(row) { row.status to asked shouldBe (Status.RENEWED to asks) }
					result.newlyLostSignatures shouldBe 0
					archived(file.readBytes()) shouldBe listOf("A First")
					waits("The revocation data that the signature of H Hidden needs")

					publish(hiding, isThere = true)
					isRenewed(asks = 1)
					archived(file.readBytes()) shouldContainExactlyInAnyOrder listOf("A First", "H Hidden")
				}
			}
	}

	test("a timestamp that was only tried would be found in a document") {
		renewal.isTried(timestamped) shouldBe false
		renewal.isTried(lab.timestamped(timestamped, StandInTimestampServer().source)) shouldBe true
	}

	test("a renewal that may not look for revocation data asks for no timestamp") {
		renewal.of(due, server, checksRevocation = false) { waits("Check that revocation checking is switched on") }
	}

	listOf(
		"that cannot be checked at the moment" to other,
		"that is not trusted" to strange,
	).forEach { (what, used) ->
		test("a timestamp server $what costs the timestamps of one document, not of each in each run") {
			renewal.of(lab.signed(first), used, beside = lab.signed(second)) {
				publish(others, isThere = false)
				val runs = List(2) { renew() }

				runs.map { (_, asked) -> asked } shouldBe listOf(2, 0)
				runs.forEach { (result, _) -> result.files.map { it.status } shouldBe List(2) { Status.ERROR } }
				(runs[0].first.files.takeLast(1) + runs[1].first.files).forEach {
					it.message.shouldNotBeNull() shouldContain
						"The certificate of the timestamp server, issued to ${used.certificate.subjectX500Principal.name
							.removePrefix("CN=")}, leads to no trusted certificate"
				}

				publish(others, isThere = true)
				if (used == other) {
					val (result, asked) = renew()
					result.files.map { it.status } to asked shouldBe (List(2) { Status.RENEWED } to 4)
				}
			}
		}
	}

	test("a timestamp server in doubt still seals a document that has all it needs before that") {
		renewal.of(lab.signed(first), other, beside = timestamped) {
			publish(others, isThere = false)
			val (result, asked) = renew()

			result.files.map { it.status } to asked shouldBe (listOf(Status.ERROR, Status.RENEWED) to 3)
		}
	}

	test("a timestamp server in doubt is asked again when the certificate of a signer or of a timestamp ends soon") {
		val soon = lab.certificate("Z Soon", signers, until = lab.day(6))
		val brief = lab.certificate("Brief Timestamp Server", servers, timeStamping = true, until = lab.day(6))
		listOf(lab.signed(soon), lab.signed(first, document = lab.stamped(withData, brief, age = 1))).forEach {
			renewal.of(it, other) {
				publish(others, isThere = false)

				List(2) { renew() }.map { (_, asked) -> asked } shouldBe List(2) { 2 }
			}
		}
	}

	test("a timestamp server that has another certificate now is out of doubt once a renewal has worked with it") {
		val soon = lab.certificate("Z Soon", signers, until = lab.day(6))
		renewal.of(lab.signed(first), server) {
			doubt(strange.certificate.encoded)
			waits("The certificate of the timestamp server, issued to Strange Timestamp Server")
		}
		renewal.of(lab.signed(soon), server, beside = lab.signed(first)) {
			doubt(strange.certificate.encoded)
			val (result, asked) = renew()

			result.files.map { it.status } to asked shouldBe (List(2) { Status.RENEWED } to 4)
		}
	}

	test("a timestamp server is asked when what is kept of it is no certificate, as in a file that somebody changed") {
		renewal.of(lab.signed(first), server) {
			doubt("no certificate".encodeToByteArray())
			val (result, asked) = renew()

			result.files.map { it.status } to asked shouldBe (listOf(Status.RENEWED) to 2)
		}
	}

	test("an extension that a user asks for gives up no signature and leaves its result to the user") {
		renewal.of(lab.signed(stranger, document = timestamped), server) {
			val (result, asked) = extend()

			result.shouldBeRight().fallsShortOf(PADES_BASELINE_LTA) shouldBe true
			asked shouldBe 2
		}
	}

	test("what a document waits for is not taken for the end of its preservation") {
		renewal.of(lab.signed(first, document = lab.signed(second, other, age = 5)), server) {
			publish(others, isThere = false)
			val judged = assess()

			judged.need to judged.reason shouldBe (RenewalNeed.NEEDED to RenewalReason.BELOW_LT)
			judged.lostSignatures.shouldBeEmpty()
			renew().first.files.single().message.shouldNotBeNull() shouldNotContain "A First"
		}
	}
})
