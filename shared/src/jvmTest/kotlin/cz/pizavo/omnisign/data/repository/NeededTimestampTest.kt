package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.ANY
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus.Status
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.Indication
import eu.europa.esig.dss.enumerations.Indication.INDETERMINATE
import eu.europa.esig.dss.enumerations.Indication.TOTAL_PASSED
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.security.cert.CertificateFactory
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies what becomes of a signature that needs a timestamp whose server nobody trusts: its certificate has expired,
 * and no other timestamp is from before that.
 *
 * Such a timestamp is passed over only where another signature can be archived without it. Else the document waits as
 * it is and costs no timestamp, since its signature is saved as soon as somebody trusts the server.
 * [UntrustedDocumentTimestampTest] is about the signatures that need none, and says how the runs are followed.
 */
class NeededTimestampTest : FunSpec({

	timeout = 6.minutes.inWholeMilliseconds

	val lab = autoClose(RevocationLab { tempdir() })
	val signers = lab.authority("Signer CA")
	val servers = lab.authority("Timestamp CA")
	val strangers = lab.authority("Strange CA")
	val trusted = arrayOf(signers to ANY, servers to ANY)
	val server = lab.certificate("Timestamp Server", servers, timeStamping = true)
	val signing = lab.certificate("Signature Timestamp Server", servers, timeStamping = true, until = lab.day(60))
	val strange = lab.certificate("Strange Timestamp Server", strangers, timeStamping = true)
	val brief = lab.certificate("Brief Strange Server", strangers, timeStamping = true, until = lab.day(6))
	val first = lab.certificate("A First", signers, until = lab.day(40))
	val expired = lab.certificate("E Expired", signers, until = lab.day(-2))
	val renewal = LabRenewal(lab, { tempdir() }, *trusted)
	val trusting = LabRenewal(lab, { tempdir() }, *trusted, strangers to ANY)

	val alone by lazy { lab.signed(expired, age = 5) }
	val under by lazy { lab.stamped(alone, strange, age = 4) }
	val lists by lazy { listOf(signers, servers, strangers).map { lab.revocationList(it, age = 3) } }

	/** [document] signed by [first], whose signature brings a revocation [list]. */
	fun signedWith(list: ByteArray, document: ByteArray): ByteArray =
		pdfSignedAsPkcs7(first, signers.certificate, document, attributes = listOf(revocationInfoArchival(list)))

	/** What says that an operation passed over a timestamp by [tsa]. */
	fun passedOver(tsa: TestPki.Leaf): LocalizableText = LocalizableText.of(
		MessageKey.WARNING_TIMESTAMP_PASSED_OVER,
		tsa.certificate.subjectX500Principal.name.removePrefix("CN="),
	)

	/**
	 * What DSS's own validator makes of each signature in [document] 100 days from now, by the name of its signer. It
	 * trusts what [renewal] trusts, and [others], and has the revocation list of the timestamp authority from that day.
	 */
	fun later(document: ByteArray, vararg others: TestPki.Leaf): Map<String, Indication> = lab.verdictsAt(
		lab.day(100), document, listOf(signers, servers) + others,
		listOf(lab.revocationList(servers, age = -100, until = lab.day(130))),
	).mapValues { (_, found) -> found.first }

	/** Check what the next runs do with the document, and how many timestamps each asks for. */
	suspend fun LabRenewal.Course.shouldRun(vararg expected: Pair<Status, Int>) {
		val runs = expected.map { renew() }

		withClue(runs) {
			runs.map { (result, asked) -> result.files.single().status to asked } shouldBe expected.toList()
		}
		runs.sumOf { (result, _) -> result.newlyLostSignatures } shouldBe 0
	}

	/** Check that the runs report [status] and leave the document as it is, without asking for a timestamp. */
	suspend fun LabRenewal.Course.shouldWait(status: Status) {
		val before = file.readBytes()

		assess().lostSignatures.shouldBeEmpty()
		shouldRun(status to 0, status to 0)
		file.readBytes() shouldBe before
	}

	mapOf(
		"one below it" to { under },
		"one below two of them" to { lab.stamped(under, brief, age = 3) },
		"one that strangers archived, but not for long" to {
			lab.stamped(lab.withRevocationData(under, lists), brief, age = 3)
		},
	).forEach { (name, document) ->
		test("a signature waits while nothing else proves it, and is archived once the server is trusted: $name") {
			renewal.of(document(), server) {
				assess().need shouldBe RenewalNeed.NEEDED
				shouldWait(Status.ERROR)

				trusting.of(file.readBytes(), server) {
					shouldRun(Status.RENEWED to 1, Status.SKIPPED to 0)
					later(file.readBytes(), strangers) shouldBe mapOf("E Expired" to TOTAL_PASSED)
				}
			}
		}
	}

	test("a signature waits for the server that proves it, though expired certificates are allowed") {
		renewal.of(under, server, allowsExpired = true) {
			shouldWait(Status.ERROR)

			trusting.of(file.readBytes(), server, allowsExpired = true) {
				shouldRun(Status.RENEWED to 1, Status.SKIPPED to 0)
				later(file.readBytes(), strangers) shouldBe mapOf("E Expired" to TOTAL_PASSED)
			}
		}
		val archived = lab.stamped(lab.withRevocationData(under, lists), strange, age = 3)
		renewal.of(archived, server, allowsExpired = true) { shouldWait(Status.SKIPPED) }
	}

	mapOf(
		"with no other timestamp" to { lab.withRevocationData(under, lists) },
		"with a timestamp of their own in the signature" to {
			lab.withRevocationData(lab.signed(expired, strange, age = 5), lists)
		},
		"beside one that a trusted server archived" to {
			val withData = lab.withRevocationData(lab.signed(first, server, age = 9), lists)
			val signed = lab.signed(expired, age = 5, document = lab.stamped(withData, server, age = 6))
			lab.withRevocationData(lab.stamped(signed, strange, age = 4), lists)
		},
	).forEach { (name, document) ->
		test("a signature that strangers archived stays as it is while nothing is due: $name") {
			renewal.of(lab.stamped(document(), strange, age = 3), server) { shouldWait(Status.SKIPPED) }
		}
	}

	mapOf("whose certificate has expired" to expired, "whose certificate is valid" to first).forEach { (name, signer) ->
		test("a trusted archive timestamp keeps a signature with a strange timestamp beside one $name") {
			val signed = lab.signed(expired, strange, age = 5, document = lab.signed(signer, age = 6))
			val withData = lab.withRevocationData(lab.stamped(signed, strange, age = 4), lists)
			renewal.of(lab.stamped(withData, server, age = 3), server) { shouldWait(Status.SKIPPED) }
		}
	}

	mapOf(
		"a timestamped one above it" to { lab.signed(first, server, document = under) },
		"another one below it" to { lab.stamped(lab.signed(first, age = 5, document = alone), strange, age = 4) },
	).forEach { (name, document) ->
		test("a signature is given up for another one until somebody trusts the server: $name") {
			renewal.of(document(), server) {
				val runs = List(2) { renew() }

				runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
					listOf(Status.RENEWED to 2, Status.SKIPPED to 0)
				runs.map { (result, _) -> result.newlyLostSignatures } shouldBe listOf(1, 0)
				val warnings = runs.first().first.files.single().warnings
				warnings shouldContain passedOver(strange).english()
				warnings.single { "E Expired" in it } shouldContain "it will be, once you trust the certificate"
				later(file.readBytes()) shouldBe mapOf("E Expired" to INDETERMINATE, "A First" to TOTAL_PASSED)

				trusting.of(file.readBytes(), server) {
					shouldRun(Status.RENEWED to 1, Status.SKIPPED to 0)
					later(file.readBytes(), strangers).values.toSet() shouldBe setOf(TOTAL_PASSED)
				}
			}
		}
	}

	mapOf(
		"that nobody archived" to { lab.signed(first, age = 9) },
		"that strangers archived, but not for long" to { lab.signed(first, server, age = 9) },
	).forEach { (name, beside) ->
		test("what alone proves a signature $name is sealed beside an archived one, for a server trusted late") {
			val withData = lab.withRevocationData(lab.stamped(beside(), strange, age = 8), lists)
			val signed = lab.signed(expired, age = 5, document = lab.stamped(withData, server, age = 6))
			val proven = lab.stamped(signed, brief, age = 4)

			listOf(false, true).forEach { allowsExpired ->
				renewal.of(proven, server, allowsExpired) {
					val runs = List(3) { renew() }

					withClue(runs) {
						runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
							listOf(Status.RENEWED to 1, Status.SKIPPED to 0, Status.SKIPPED to 0)
					}
					later(file.readBytes()) shouldBe mapOf("A First" to TOTAL_PASSED, "E Expired" to INDETERMINATE)
					later(file.readBytes(), strangers).values.toSet() shouldBe setOf(TOTAL_PASSED)
				}
			}
		}
	}

	/** What a run does with a document, how many timestamps it asks for and how many signatures it gives up. */
	suspend fun LabRenewal.Course.outcomes(count: Int): List<Triple<Status, Int, Int>> = List(count) { renew() }
		.map { (result, asked) -> Triple(result.files.single().status, asked, result.newlyLostSignatures) }

	mapOf(false to 1, true to 0).forEach { (allowsExpired, lost) ->
		val old by lazy { listOf(signers, servers, strangers).map { lab.revocationList(it, age = 7) } }
		listOf<Triple<String, Pair<RenewalReason, Boolean>, () -> ByteArray>>(
			Triple("with a timestamp of its own", RenewalReason.LT_NOT_SEALED to false) {
				lab.withRevocationData(
					lab.stamped(
						lab.signed(expired, age = 5, document = lab.signed(first, signing, age = 6)), strange, age = 4,
					),
					lists,
				)
			},
			Triple("that strangers alone archived", RenewalReason.BELOW_LT to false) {
				val signed = lab.signed(expired, age = 5, document = lab.signed(first, age = 6))
				lab.stamped(lab.withRevocationData(lab.stamped(signed, strange, age = 4), lists), strange, age = 2)
			},
			Triple("with old revocation data that strangers archived", RenewalReason.LT_REFRESH_NEEDED to true) {
				val signed = lab.signed(expired, age = 5, document = lab.signed(first, signing, age = 6))
				lab.stamped(lab.withRevocationData(lab.stamped(signed, strange, age = 4), old), strange, age = 2)
			},
			Triple(
				"with old revocation data under strange timestamps that claim to be older than the trusted one below",
				RenewalReason.LT_REFRESH_NEEDED to true,
			) {
				val signed = lab.signed(expired, age = 5, document = lab.signed(first, signing, age = 6))
				val claimed = lab.stamped(lab.stamped(signed, server, age = 2), strange, age = 4)
				lab.stamped(lab.withRevocationData(claimed, old), strange, age = 4)
			},
		).forEach { (name, need, document) ->
			test("what alone proves a signature is sealed with one $name, expired ones allowed: $allowsExpired") {
				renewal.of(document(), server, allowsExpired) {
					val assessment = assess()
					assessment.reason to assessment.sealsRefresh shouldBe need
					assessment.lostSignatures.map { it.signer } shouldBe List(lost) { "E Expired" }

					outcomes(3) shouldBe listOf(
						Triple(Status.RENEWED, 1, lost), Triple(Status.SKIPPED, 0, 0), Triple(Status.SKIPPED, 0, 0),
					)
					later(file.readBytes()) shouldBe mapOf("A First" to TOTAL_PASSED, "E Expired" to INDETERMINATE)
					later(file.readBytes(), strangers).values.toSet() shouldBe setOf(TOTAL_PASSED)
				}
			}
		}
	}

	mapOf<String, (ByteArray) -> ByteArray>(
		"below" to { list -> lab.signed(expired, age = 5, document = signedWith(list, lab.blankPdf())) },
		"above" to { list -> signedWith(list, alone) },
	).forEach { (name, signed) ->
		test("what alone proves a signature is sealed with the data about its server that the one $name it brought") {
			renewal.of(lab.stamped(signed(lists.last()), strange, age = 4), server) {
				outcomes(3) shouldBe
					listOf(Triple(Status.RENEWED, 1, 1), Triple(Status.SKIPPED, 0, 0), Triple(Status.SKIPPED, 0, 0))
				later(file.readBytes(), strangers).values.toSet() shouldBe setOf(TOTAL_PASSED)
			}
		}
	}

	listOf(false, true).forEach { allowsExpired ->
		test("a signature is given up again once the other one is due, expired certificates allowed: $allowsExpired") {
			val ending = lab.certificate("Ending Server", servers, timeStamping = true, until = lab.day(6))

			/** Check that the next run gives the first signature up, and asks for [timestamps] for the other one. */
			suspend fun LabRenewal.Course.shouldGiveUp(timestamps: Int) {
				assess().lostSignatures.map { it.signer to it.isUntrusted } shouldBe listOf("E Expired" to true)
				val (result, asked) = renew()

				withClue(result) { result.files.single().status to asked shouldBe (Status.RENEWED to timestamps) }
			}

			val document = lab.stamped(lab.signed(first, age = 5, document = alone), strange, age = 4)
			renewal.of(document, ending, allowsExpired) {
				shouldGiveUp(timestamps = 2)

				renewal.of(file.readBytes(), server, allowsExpired) {
					shouldGiveUp(timestamps = 1)
					shouldRun(Status.SKIPPED to 0, Status.SKIPPED to 0)
					later(file.readBytes()) shouldBe mapOf("E Expired" to INDETERMINATE, "A First" to TOTAL_PASSED)
				}
			}
		}
	}

	test("no timestamp is spent beside an archived signature while there is no data about the server that proves one") {
		val withData = lab.withRevocationData(lab.signed(first, server, age = 8), lists.take(2))
		val signed = lab.signed(expired, age = 5, document = lab.stamped(withData, server, age = 6))
		renewal.of(lab.stamped(signed, strange, age = 4), server) {
			val runs = List(2) { renew() }

			runs.map { (result, asked) -> Triple(result.files.single().status, asked, result.newlyLostSignatures) }
				.shouldBe(listOf(Triple(Status.SKIPPED, 0, 1), Triple(Status.SKIPPED, 0, 0)))
			assess().lostSignatures.map { it.signer to it.isUntrusted } shouldBe listOf("E Expired" to true)
		}
	}

	mapOf(
		"its own" to { lab.signed(expired, signing, age = 5) },
		"one over the document" to { lab.stamped(alone, server, age = 5) },
	).forEach { (name, proven) ->
		test("a signature with another timestamp from before its certificate expired needs none: $name") {
			renewal.of(lab.stamped(proven(), strange, age = 4), server) {
				shouldRun(Status.RENEWED to 1, Status.SKIPPED to 0)
				later(file.readBytes()) shouldBe mapOf("E Expired" to TOTAL_PASSED)
			}
		}
	}

	test("a signature is not given up while the issuer of the one server that proves it cannot be downloaded") {
		val absent = lab.authority("Absent CA", servers)
		val remote = lab.withoutIssuers(
			lab.certificate(
				"Remote Server", absent, timeStamping = true, issuerPath = "/absent.crt", until = lab.day(60),
			),
		)
		renewal.of(lab.stamped(alone, remote, age = 4), server) {
			shouldWait(Status.ERROR)

			lab.published["/absent.crt"] = absent.certificate.encoded
			shouldRun(Status.RENEWED to 1, Status.SKIPPED to 0)
			later(file.readBytes()) shouldBe mapOf("E Expired" to TOTAL_PASSED)
		}
	}

	val top = lab.authority("Top CA", servers)
	val middle = lab.authority("Middle CA", top)
	val lone = lab.withoutIssuers(
		lab.certificate("Lone Server", middle, timeStamping = true, issuerPath = "/middle.p7c", until = lab.day(60)),
	)
	lab.published["/middle.p7c"] = CertificateFactory.getInstance("X.509")
		.generateCertPath(listOf(middle.certificate, top.certificate)).getEncoded("PKCS7")
	mapOf(
		"written by somebody else" to { lab.copiesBy(strangers, middle).single() },
		"without the one above it" to { middle },
	).forEach { (name, authority) ->
		test("a trusted server is waited for when the document has a certificate of its authority that is $name") {

			/** [document] with a strange timestamp that came with that certificate. */
			fun misled(document: ByteArray): ByteArray =
				lab.stamped(document, strange, age = 0).withAnotherCertificate(authority().certificate)

			val proven = lab.stamped(alone, lone, age = 4)
			renewal.of(proven, server) { shouldRun(Status.RENEWED to 1, Status.SKIPPED to 0) }
			renewal.of(misled(proven), server) {
				shouldWait(Status.ERROR)

				LabRenewal(lab, { tempdir() }, *trusted, middle to ANY).of(file.readBytes(), server) {
					shouldRun(Status.RENEWED to 1, Status.SKIPPED to 0)
					later(file.readBytes(), middle) shouldBe mapOf("E Expired" to TOTAL_PASSED)
				}
			}
			renewal.of(misled(lab.stamped(lab.signed(first, age = 5), lone, age = 4)), server) {
				shouldRun(Status.RENEWED to 2, Status.SKIPPED to 0)
				later(file.readBytes()) shouldBe mapOf("A First" to TOTAL_PASSED)
			}
		}
	}

	test("an extension by hand and its dialog count every timestamp while a signature needs one") {

		/** What strangers make of the signature of [signer], up to an archive timestamp. */
		fun archivedByStrangers(signer: TestPki.Leaf): ByteArray =
			lab.stamped(lab.signed(signer, age = 5), strange, age = 4)
				.let { lab.stamped(lab.withRevocationData(it, lists), strange, age = 3) }

		renewal.of(archivedByStrangers(expired), server) {
			inspect().level shouldBe PADES_BASELINE_LTA
			extend().let { (result, asked) ->
				result.shouldBeLeft().details.orEmpty() shouldContain "Expired signature found"
				asked shouldBe 0
			}
		}
		renewal.of(archivedByStrangers(first), server) {
			inspect().level shouldBe PADES_BASELINE_B
			extend().let { (result, asked) ->
				val warnings = result.shouldBeRight().annotatedWarnings.map { it.summary }
				warnings shouldContain passedOver(strange)
				warnings shouldNotContain passedOver(server)
				asked shouldBe 2
			}
		}
	}
})
