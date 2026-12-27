package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.ANY
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus.Status
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication.TOTAL_PASSED
import cz.pizavo.omnisign.e2e.TestPki
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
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
	val root = lab.authority("Root CA")
	val issuing = lab.authority("Issuing CA", root)
	val trusted = arrayOf(signers to ANY, servers to ANY, others to ANY, hiding to ANY)
	val server = lab.certificate("Timestamp Server", servers, timeStamping = true)
	val other = lab.certificate("Other Timestamp Server", others, timeStamping = true)
	val strange = lab.certificate("Strange Timestamp Server", strangers, timeStamping = true)
	val ending = lab.certificate("Ending Timestamp Server", others, timeStamping = true, until = lab.day(20))
	val brief = lab.certificate("Brief Timestamp Server", servers, timeStamping = true, until = lab.day(6))
	val soon = lab.certificate("Z Soon", signers, until = lab.day(6))
	val first = lab.certificate("A First", signers)
	val second = lab.certificate("B Second", signers)
	val hidden = lab.certificate("H Hidden", hiding)
	val stranger = lab.certificate("S Stranger", strangers)
	val expired = lab.certificate("E Expired", signers, until = lab.day(-2))
	val renewal = LabRenewal(lab, { tempdir() }, *trusted)
	val underRoot = LabRenewal(lab, { tempdir() }, *trusted, root to ANY)
	val withRoot = LabRenewal(lab, { tempdir() }, *trusted, root to ANY, issuing to ANY)
	val published = lab.published.toMap()

	beforeTest { lab.published.putAll(published) }

	val timestamped by lazy { lab.signed(first, server, age = 5) }
	val withData by lazy {
		lab.withRevocationData(timestamped, listOf(signers, servers).map { lab.revocationList(it, age = 1) })
	}

	/** A signed document whose list of [others] is newer than its timestamp, but older than any that comes later. */
	val withOldData by lazy {
		lab.withRevocationData(
			lab.signed(first, other, age = 5),
			listOf(lab.revocationList(signers, age = 1), lab.revocationList(others, age = 3)),
		)
	}

	/** The signed document whose archive timestamp ends so soon that the next run is to renew it. */
	val due by lazy { lab.stamped(withData, ending, age = 1) }

	/** [document] with later signatures of B Second and H Hidden, both timestamped by [server] [age] days ago. */
	fun later(age: Int, document: ByteArray = due): ByteArray =
		lab.signed(hidden, server, age, document = lab.signed(second, server, age, document = document))

	/** Someone whose certificate a responder answers for that needs data of its own, from the list of [hiding]. */
	val online by lazy { lab.certificate("O Online", hiding, ocspPath = "/ocsp/online") }
	val responder by lazy { lab.certificate("Responder", hiding, ocspSigning = true, noCheck = false) }

	/** A responder that answers for certificates of [issuing], but needs data of its own from the list of [root]. */
	val central by lazy { lab.certificate("Central Responder", root, ocspSigning = true, noCheck = false) }
	val remote by lazy {
		lab.certificate("R Remote", issuing, ocspPath = "/ocsp/remote")
			.also { lab.published["/ocsp/remote"] = lab.ocspResponse(it, issuing, central) }
	}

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

	test("what is missing for one later signature alone holds up neither the archive timestamp nor another one") {
		renewal.of(later(age = 4), server) {
			publish(hiding, isThere = false)
			val (result, asked) = renew()
			val row = result.files.single()
			withClue(row) { row.status to asked shouldBe (Status.RENEWED to 1) }
			result.newlyLostSignatures shouldBe 0
			archived(file.readBytes()) shouldContainExactlyInAnyOrder listOf("A First", "B Second")

			waits("The revocation data that the signature of H Hidden needs")

			publish(hiding, isThere = true)
			isRenewed(asks = 1)
			archived(file.readBytes()) shouldContainExactlyInAnyOrder listOf("A First", "B Second", "H Hidden")
		}
	}

	test("a signature that would be archived without newer data for it holds up the document, and only it is named") {
		renewal.of(later(age = 0), server) {
			publish(signers, isThere = false)
			waits("The revocation data that the signature of B Second needs")

			publish(signers, isThere = true)
			isRenewed(asks = 1)
			archived(file.readBytes()) shouldContainExactlyInAnyOrder listOf("A First", "B Second", "H Hidden")
		}
	}

	test("an archive timestamp whose certificate ends within days waits for no data") {
		val sealed = lab.stamped(withData, brief, age = 1)
		listOf(
			Triple(later(age = 0, document = sealed), 1, listOf("A First", "B Second", "H Hidden")),
			Triple(lab.signed(second, document = sealed), 2, listOf("A First", "B Second")),
		).forEach { (document, asks, all) ->
			renewal.of(document, server) {
				publish(signers, isThere = false)
				isRenewed(asks).any { "evocation data" in it } shouldBe true
				archived(file.readBytes()) shouldContainExactlyInAnyOrder all
			}
		}
	}

	test("a renewal still waits when only a signer's certificate ends soon, or a covered or given-up timestamp's") {
		val lists = listOf(signers, servers).map { lab.revocationList(it, age = 8) }
		val sealed = lab.stamped(lab.withRevocationData(lab.signed(soon, brief, age = 9), lists), ending, age = 7)
		renewal.of(later(age = 0, document = lab.signed(stranger, brief, age = 3, document = sealed)), server) {
			publish(signers, isThere = false)
			waits("The revocation data that the signature of B Second needs", lost = 1)
		}
	}

	test("the data for a timestamp server counts for each signature it timestamped") {
		renewal.of(later(age = 0), server) {
			listOf(servers, hiding).forEach { publish(it, isThere = false) }
			waits("The revocation data that the signature of B Second needs")
		}
	}

	test("a signature waits alone for the data about an OCSP responder that answered for no other") {
		lab.published["/ocsp/online"] = lab.ocspResponse(online, hiding, responder)
		val signed = lab.signed(online, server, age = 4, document = due)
		renewal.of(lab.signed(second, server, age = 4, document = signed), server) {
			publish(hiding, isThere = false)
			val (result, asked) = renew()
			val row = result.files.single()
			withClue(row) { row.status to asked shouldBe (Status.RENEWED to 1) }
			archived(file.readBytes()) shouldContainExactlyInAnyOrder listOf("A First", "B Second")
			waits("The revocation data that the signature of O Online needs")

			publish(hiding, isThere = true)
			isRenewed(asks = 1)
			archived(file.readBytes()) shouldContainExactlyInAnyOrder listOf("A First", "B Second", "O Online")
		}
	}

	test("data about the OCSP responder of a signature that is given up is not waited for") {
		val lapsed = lab.certificate("L Lapsed", hiding, ocspPath = "/ocsp/lapsed", until = lab.day(-2))
		lab.published["/ocsp/lapsed"] = lab.ocspResponse(lapsed, hiding, responder)
		renewal.of(lab.signed(lapsed, document = timestamped), server) {
			publish(hiding, isThere = false)
			isRenewed(asks = 2, lost = 1)
			archived(file.readBytes()) shouldBe listOf("A First")
		}
	}

	test("a signature waits for data about an OCSP responder only as long as it has no other that is new enough") {
		val near = lab.certificate("N Near", issuing)
		val both = lab.certificate("B Both", issuing, ocspPath = "/ocsp/both", listed = true)
		lab.published["/ocsp/both"] = lab.ocspResponse(both, issuing, central)
		val sealed = lab.stamped(
			lab.withRevocationData(
				lab.signed(near, server, age = 5),
				listOf(issuing, servers).map { lab.revocationList(it, age = 1) },
			),
			ending, age = 1,
		)

		withRoot.of(lab.signed(both, server, age = 5), server) {
			publish(root, isThere = false)
			extend().first.shouldBeRight().revocationDataMissing shouldBe false
			isRenewed(asks = 1)
		}
		withRoot.of(lab.signed(remote, server, document = sealed), server) {
			waits("The revocation data that the signature of R Remote needs")

			publish(root, isThere = true)
			isRenewed(asks = 1)
			archived(file.readBytes(), root, issuing) shouldContainExactlyInAnyOrder listOf("N Near", "R Remote")
		}
	}

	test("a signature waits for data about its OCSP responder also beside another that has an answer of it") {
		/** [document] with day-old lists and an answer of [central] for the last signer, [signer]. */
		fun answered(signer: TestPki.Leaf, document: ByteArray) = lab.withRevocationData(
			document,
			listOf(issuing, servers).map { lab.revocationList(it, age = 1) },
			listOf(lab.ocspResponse(signer, issuing, central, made = lab.day(-1), asOf = lab.day(-1))),
		)

		val lapsed = lab.certificate("L Lapsed", issuing, ocspPath = "/ocsp/nowhere", until = lab.day(-2))
		val earlier = lab.certificate("E Earlier", issuing, ocspPath = "/ocsp/nowhere")
		val near = lab.certificate("N Near", issuing)
		val besideLost = answered(lapsed, lab.signed(lapsed, server, age = 1))
		val signedTwice = lab.signed(earlier, server, age = 4, document = lab.signed(near, server, age = 5))
		val besideWaiting = lab.stamped(answered(earlier, signedTwice), ending, age = 1)

		listOf(
			Triple(besideLost, 1, listOf("R Remote")),
			Triple(besideWaiting, 0, listOf("N Near", "E Earlier", "R Remote")),
		).forEach { (document, lost, all) ->
			withRoot.of(lab.signed(remote, server, document = document), server) {
				publish(root, isThere = false)
				waits("The revocation data that the signature of R Remote needs", lost = lost)

				publish(root, isThere = true)
				isRenewed(asks = 1)
				archived(file.readBytes(), root, issuing) shouldContainExactlyInAnyOrder all
			}
		}
	}

	test("a signature that would be archived without newer data about its OCSP responder holds up the document") {
		lab.published["/ocsp/online"] = lab.ocspResponse(online, hiding, responder)
		val withData = lab.withRevocationData(
			lab.signed(hidden, server, age = 5), listOf(hiding, servers).map { lab.revocationList(it, age = 1) },
		)
		val signed = lab.signed(online, server, document = lab.stamped(withData, ending, age = 1))
		renewal.of(lab.signed(second, server, document = signed), server) {
			publish(hiding, isThere = false)
			waits("The revocation data that the signature of O Online needs")

			publish(hiding, isThere = true)
			isRenewed(asks = 1)
			archived(file.readBytes()) shouldContainExactlyInAnyOrder listOf("H Hidden", "O Online", "B Second")
		}
	}

	test("an archive timestamp is renewed with old data about the OCSP responder of an archived signature") {
		val answer = lab.ocspResponse(online, hiding, responder, made = lab.day(-3), asOf = lab.day(-3))
		val signed = lab.withRevocationData(
			lab.signed(online, server, age = 5),
			listOf(lab.revocationList(servers, age = 1), lab.revocationList(hiding, age = 3)),
			listOf(answer),
		)
		val sealed = lab.stamped(signed, ending, age = 1)
		listOf(sealed, lab.signed(second, server, age = 4, document = sealed)).forEach {
			renewal.of(it, server) {
				publish(hiding, isThere = false)
				val result = extend().first.shouldBeRight()

				listOf(result.revocationDataMissing, result.missingDataUnobtainable, result.hidesMissingData) shouldBe
					listOf(true, false, false)
				isRenewed(asks = 1)
			}
		}
	}

	test("data that no signature is known to need, as for a timestamp before them all, counts once one is brought up") {
		val early = lab.certificate("Early Timestamp Server", hiding, timeStamping = true)
		val signed = lab.signed(first, server, age = 5, document = lab.stamped(lab.blankPdf(), early, age = 6))
		val withData =
			lab.withRevocationData(signed, listOf(signers, servers).map { lab.revocationList(it, age = 1) })
		val sealed = lab.stamped(withData, ending, age = 1)
		publish(hiding, isThere = false)

		renewal.of(sealed, server) { isRenewed(asks = 1) }
		renewal.of(lab.signed(second, server, age = 4, document = sealed), server) {
			waits("The revocation data that the signature of B Second needs")
		}
	}

	test("an archive timestamp that is due is renewed with old data for its server, also beside a later signature") {
		val archived = lab.stamped(withOldData, ending, age = 1)
		listOf(archived, lab.signed(second, server, age = 4, document = archived)).forEach {
			renewal.of(it, server) {
				publish(others, isThere = false)
				isRenewed(asks = 1)
			}
		}
	}

	/** A signed document to which a PDF viewer added the data about its signature and then a timestamp by [tsa]. */
	fun sealedByViewer(tsa: TestPki.Leaf = other): ByteArray =
		lab.stamped(
			lab.withViewerData(lab.signed(first, age = 5), lab.revocationList(signers, age = 4)), tsa, age = 3,
		)

	test("a document that a PDF viewer sealed is archived with a later signature, as the data for its seal is had") {
		renewal.of(lab.signed(second, document = sealedByViewer()), server) {
			extend().first.shouldBeRight().revocationDataMissing.shouldBeFalse()

			isRenewed(asks = 2)
			archived(file.readBytes()) shouldContainExactlyInAnyOrder listOf("A First", "B Second")
		}
	}

	/** What the authority of the server that sealed a document says of it. */
	val revoked by lazy { lab.revocationList(others, age = 2, other to lab.day(-4)) }
	val weak by lazy { lab.revocationList(others, age = 2, algorithm = "SHA1withRSA") }
	val early by lazy { lab.revocationList(others, age = 5) }
	val young by lazy {
		lab.certificate("Young Timestamp Server", others, timeStamping = true, from = lab.day(-4))
	}
	listOf<Triple<String, () -> ByteArray, () -> ByteArray?>>(
		Triple("nobody has any", { sealedByViewer() }, { null }),
		Triple("the published one says that it was revoked", { sealedByViewer() }, { revoked }),
		Triple(
			"that in the document says that it was revoked", { lab.withViewerData(sealedByViewer(), revoked) },
			{ published.getValue(lab.listPath(others)) },
		),
		Triple("that in the document was signed with SHA-1", { lab.withViewerData(sealedByViewer(), weak) }, { null }),
		Triple(
			"that in the document is older than the server's certificate",
			{ lab.withViewerData(sealedByViewer(young), early) }, { early },
		),
	).forEach { (why, sealed, online) ->
		test("a document waits for data about the server that sealed it: $why") {
			val document = lab.signed(second, document = sealed())
			val path = lab.listPath(others)
			online()?.let { lab.published[path] = it } ?: lab.published.remove(path)

			renewal.of(document, server) {
				val result = extend().first.shouldBeRight()

				result.revocationDataMissing.shouldBeTrue()
				result.annotatedWarnings.map { it.summary } shouldContain
					LocalizableText.of(MessageKey.WARNING_REVOCATION_STATUS_UNKNOWN, "1 certificate")
				waits("The revocation data that the signature of A First needs", "for that of a timestamp on it")
			}
		}
	}

	/**
	 * Have [document], which holds the data that [about] tells about an authority below [root], extended by hand and
	 * renewed. Either says that data is missing for the signature of [signer] when it [isMissing], and otherwise the
	 * renewal asks for as many timestamps as [asks] says.
	 */
	suspend fun checkUnderRoot(about: String, document: ByteArray, isMissing: Boolean, signer: String, asks: Int) =
		underRoot.of(document, server) {
			listOf(PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { level ->
				withClue("$about, $level") {
					extend(level).first.shouldBeRight().revocationDataMissing shouldBe isMissing
				}
			}
			if (isMissing) waits("The revocation data that the signature of $signer needs") else isRenewed(asks)
		}

	test("a document waits for data about the authority above the server that sealed it") {
		val chained = lab.certificate("Chained Timestamp Server", issuing, timeStamping = true)
		val ofServer = lab.revocationList(issuing, age = 2)
		val good = lab.revocationList(root, age = 2)
		val sha1 = lab.revocationList(root, age = 2, algorithm = "SHA1withRSA")
		val revoking = lab.revocationList(root, age = 1, issuing to lab.day(-4))
		publish(root, isThere = false)

		listOf(
			Triple("good", listOf(good), false),
			Triple("good, with that about the server", listOf(good, ofServer), false),
			Triple("signed with SHA-1", listOf(sha1), true),
			Triple("signed with SHA-1, with that about the server", listOf(sha1, ofServer), true),
			Triple("good, and newer that says revoked", listOf(good, revoking), true),
		).forEach { (about, lists, isMissing) ->
			val sealed = lists.fold(sealedByViewer(chained)) { document, list -> lab.withViewerData(document, list) }
			checkUnderRoot(about, lab.signed(second, document = sealed), isMissing, "A First", asks = 2)
		}
	}

	test("a document waits for the list about a server while that names a revoked responder and cannot be had") {
		val answered =
			lab.certificate("Answered Timestamp Server", issuing, timeStamping = true, ocspPath = "/ocsp/answered")
		val near = lab.certificate("Near Responder", issuing, ocspSigning = true, noCheck = false)
		val revoking = lab.revocationList(issuing, age = 1, near to lab.day(-3))
		val answer = lab.ocspResponse(answered, issuing, near, made = lab.day(-2), asOf = lab.day(-2))
		val document = lab.withRevocationData(sealedByViewer(answered), listOf(revoking), listOf(answer))
		lab.published["/ocsp/answered"] = lab.ocspResponse(answered, issuing, near)
		publish(issuing, isThere = false)

		underRoot.of(lab.signed(second, document = document), server) {
			waits("The revocation data that the signature of A First needs")

			lab.published[lab.listPath(issuing)] = revoking
			isRenewed(asks = 2)
		}
	}

	test("a document waits for data about the authority above a signer") {
		val signed = lab.withViewerData(
			lab.signed(lab.certificate("C Chained", issuing), server, age = 5), lab.revocationList(issuing, age = 4),
		)
		publish(root, isThere = false)

		listOf("SHA256withRSA" to false, "SHA1withRSA" to true).forEach { (algorithm, isMissing) ->
			val document = lab.withViewerData(signed, lab.revocationList(root, age = 1, algorithm = algorithm))
			checkUnderRoot("signed with $algorithm", document, isMissing, "C Chained", asks = 1)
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
		listOf(lab.signed(soon), lab.signed(first, document = lab.stamped(withData, brief, age = 1))).forEach {
			renewal.of(it, other) {
				publish(others, isThere = false)

				List(2) { renew() }.map { (_, asked) -> asked } shouldBe List(2) { 2 }
			}
		}
	}

	test("a timestamp server that has another certificate now is out of doubt once a renewal has worked with it") {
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

	test("the result of an extension says whether data is missing for a signature that it brought up") {
		listOf(signers to true, hiding to false).forEach { (missing, isHidden) ->
			renewal.of(later(age = if (isHidden) 0 else 4), server) {
				publish(missing, isThere = false)
				val result = extend().first.shouldBeRight()

				listOf(result.revocationDataMissing, result.missingDataUnobtainable, result.hidesMissingData) shouldBe
					listOf(true, false, isHidden)
			}
			publish(missing, isThere = true)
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
