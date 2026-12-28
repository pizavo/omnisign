package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.service.FileRenewalCheckCache
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.ANY
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus.Status
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.Indication
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies renewal by a configured timestamp server that nobody trusts. A document keeps the timestamp it brings, as
 * its authority can be trusted at any later time, and exactly that timestamp then saves the signatures. The run says
 * so once, and the runs after it ask for nothing until the timestamp itself is due.
 *
 * Every run starts from the files that the one before left, as those of a scheduled renewal do, and the timestamp
 * servers count what they are asked for ([LabRenewal]).
 */
class UntrustedTimestampServerTest : FunSpec({

	timeout = 6.minutes.inWholeMilliseconds

	val lab = autoClose(RevocationLab { tempdir() })
	val signers = lab.authority("Signer CA")
	val servers = lab.authority("Timestamp CA")
	val owners = lab.authority("Own CA")
	val strangers = lab.authority("Strange CA")
	val trusted = arrayOf(signers to ANY, servers to ANY)
	val signing = lab.certificate("Signature Timestamp Server", servers, timeStamping = true, until = lab.day(60))
	val ending = lab.certificate("Ending Timestamp Server", servers, timeStamping = true, until = lab.day(20))
	val own = lab.certificate("Own Timestamp Server", owners, timeStamping = true)
	val former = lab.certificate("Former Own Server", owners, timeStamping = true, until = lab.day(300))
	val expiring = lab.certificate("Expiring Own Server", owners, timeStamping = true, until = lab.day(15))
	val strange = lab.certificate("Strange Timestamp Server", strangers, timeStamping = true)
	val alone = lab.certificate("Self-signed Server", null, timeStamping = true)
	val first = lab.certificate("A First", signers, until = lab.day(40))
	val second = lab.certificate("B Second", signers, until = lab.day(40))
	val renewal = LabRenewal(lab, { tempdir() }, *trusted)
	val trusting = LabRenewal(lab, { tempdir() }, *trusted, owners to ANY)

	val timestamped by lazy { lab.signed(first, signing, age = 5) }
	val withData by lazy {
		lab.withRevocationData(timestamped, listOf(signers, servers).map { lab.revocationList(it, age = 1) })
	}
	val archived by lazy { lab.stamped(withData, own, age = 2) }

	/** The warning [key] about [tsa]. */
	fun warning(key: MessageKey, tsa: TestPki.Leaf): LocalizableText =
		LocalizableText.of(key, tsa.certificate.subjectX500Principal.name.removePrefix("CN="))

	/** What the run says that adds a timestamp by [tsa]. */
	fun added(tsa: TestPki.Leaf): LocalizableText = warning(MessageKey.WARNING_TIMESTAMP_SERVER_UNTRUSTED, tsa)

	/**
	 * What DSS's own validator makes of the signatures in [document] 100 days from now, when of all the certificates in
	 * it only that of [own] is still valid, if the authority of that server is trusted by then or not. That authority
	 * publishes its revocation list in either case.
	 */
	fun later(document: ByteArray, isOwnTrusted: Boolean): Map<String, Indication> {
		val anchors = listOf(signers, servers) + listOf(owners).filter { isOwnTrusted }
		val list = lab.revocationList(owners, age = -100, until = lab.day(130))
		return lab.verdictsAt(lab.day(100), document, anchors, listOf(list)).mapValues { (_, found) -> found.first }
	}

	/** What each of [count] runs does with the documents, and how many timestamps it asks for. */
	suspend fun LabRenewal.Course.runs(count: Int): List<Pair<List<Status>, Int>> =
		List(count) { renew().let { (result, asked) -> result.files.map { it.status } to asked } }

	val sound = listOf<Triple<String, RenewalReason, () -> ByteArray>>(
		Triple("a signature at B-T", RenewalReason.BELOW_LT) { timestamped },
		Triple("revocation data that nothing seals", RenewalReason.LT_NOT_SEALED) { withData },
		Triple("an archive timestamp that is due", RenewalReason.TIMESTAMP_EXPIRING) {
			lab.stamped(withData, ending, age = 1)
		},
	)

	sound.forEach { (what, reason, document) ->
		test("one renewal by the server brings a document up and says once what its timestamp is worth: $what") {
			val before = document()
			renewal.of(before, own) {
				assess().reason shouldBe reason

				val runs = List(3) { renew() }

				val rows = runs.map { (result, _) -> result.files.single() }
				withClue(rows) {
					rows.map { it.status } shouldBe listOf(Status.RENEWED, Status.SKIPPED, Status.SKIPPED)
					rows.map { it.warnings } shouldBe listOf(listOf(added(own).english()), emptyList(), emptyList())
				}
				runs.map { (_, asked) -> asked } shouldBe listOf(1, 0, 0)
				file.readBytes().copyOf(before.size) shouldBe before
			}
		}

		test("the timestamp saves the signature when its authority is trusted only after the others ended: $what") {
			renewal.of(document(), own) {
				runs(1) shouldBe listOf(listOf(Status.RENEWED) to 1)

				val renewed = file.readBytes()
				later(renewed, isOwnTrusted = false).getValue("A First") shouldBe Indication.INDETERMINATE
				later(renewed, isOwnTrusted = true) shouldBe mapOf("A First" to Indication.TOTAL_PASSED)
				trusting.of(renewed, own) { runs(2) shouldBe List(2) { listOf(Status.SKIPPED) to 0 } }
			}
		}

		test("an extension by hand adds the timestamp, warns of it and spares the next runs another one: $what") {
			renewal.of(document(), own) {
				val (extended, asked) = extend()

				val result = extended.shouldBeRight()
				result.achievedLevel shouldBe PADES_BASELINE_LTA
				result.annotatedWarnings.map { it.summary } shouldBe listOf(added(own))
				asked shouldBe 1

				file.writeBytes(result.outputBytes)
				inspect().level shouldBe PADES_BASELINE_LTA
				runs(2) shouldBe List(2) { listOf(Status.SKIPPED) to 0 }
			}
		}
	}

	test("a signature without a timestamp is not archived by the server, which is asked once a week at most") {
		val before = lab.signed(first)
		renewal.of(before, own) {
			val runs = List(3) { renew() }

			val rows = runs.map { (result, _) -> result.files.single() }
			rows.map { it.status } shouldBe List(3) { Status.ERROR }
			runs.map { (_, asked) -> asked } shouldBe listOf(2, 0, 0)
			rows.last().message.shouldNotBeNull() shouldContain "The certificate of the timestamp server, issued to " +
				"Own Timestamp Server, leads to no trusted certificate, or its revocation data cannot be obtained"
			file.readBytes() shouldBe before
		}
	}

	val undated by lazy { lab.stamped(lab.signed(first, age = 6), strange, age = 5) }
	val undatedWithData by lazy {
		lab.withRevocationData(undated, listOf(signers, servers, strangers).map { lab.revocationList(it, age = 4) })
	}

	listOf<Triple<String, List<Pair<Status, Int>>, () -> ByteArray>>(
		Triple("a strange one", List(3) { Status.ERROR to 0 }) { undated },
		Triple("one by the server", List(3) { Status.ERROR to 0 }) { lab.stamped(lab.signed(first), own, age = 0) },
		Triple("a strange one over a signature that does not verify, too", List(3) { Status.ERROR to 0 }) {
			val broken = lab.signed(second, age = 6).withoutCertificates()
			lab.stamped(lab.signed(first, signing, age = 5, document = broken), strange, age = 4)
		},
		Triple(
			"a strange one with the data about its server",
			listOf(Status.RENEWED to 1, Status.SKIPPED to 0, Status.SKIPPED to 0),
		) { undatedWithData },
		Triple("strange ones that archived it", List(3) { Status.SKIPPED to 0 }) {
			lab.stamped(undatedWithData, strange, age = 3)
		},
		Triple("one by the server that archived it", List(3) { Status.SKIPPED to 0 }) {
			lab.stamped(undatedWithData, own, age = 3)
		},
		Triple("one by the server that archived it, over another signature", List(3) { Status.SKIPPED to 0 }) {
			lab.stamped(lab.signed(second, signing, age = 3, document = undatedWithData), own, age = 2)
		},
	).forEach { (what, expected, document) ->
		test("the server, once known, is not asked for a timestamp in the place of one it cannot replace: $what") {
			renewal.of(timestamped, own, beside = document()) {
				file.writeBytes(extend().first.shouldBeRight().outputBytes)

				runs(3) shouldBe expected.map { (status, asked) -> listOf(Status.SKIPPED, status) to asked }
			}
		}
	}

	test("a signature that strangers timestamped costs two timestamps once, while the server is not known yet") {
		renewal.of(undatedWithData, own) {
			runs(4) shouldBe listOf(
				listOf(Status.ERROR) to 2, listOf(Status.RENEWED) to 1, listOf(Status.SKIPPED) to 0,
				listOf(Status.SKIPPED) to 0,
			)
		}
	}

	test("the server replaces the timestamps of strangers from the day on that its authority is trusted") {
		trusting.of(undated, own) {
			distrust(own, owners)

			runs(2) shouldBe listOf(listOf(Status.RENEWED) to 2, listOf(Status.SKIPPED) to 0)
			later(file.readBytes(), isOwnTrusted = true) shouldBe mapOf("A First" to Indication.TOTAL_PASSED)
		}
	}

	test("an extension by hand and its dialog count every timestamp that the server cannot replace") {
		renewal.of(undated, own) {
			inspect().level shouldBe PADES_BASELINE_B
			distrust(own, owners)

			inspect().level shouldBe PADES_BASELINE_T
			val (extended, asked) = extend()
			extended.shouldBeRight().achievedLevel to asked shouldBe (PADES_BASELINE_T to 1)
		}
	}

	test("a self-signed server, which needs no revocation data, archives a signature without a timestamp") {
		renewal.of(lab.signed(first), alone) {
			val (result, asked) = renew()

			result.files.single().status to asked shouldBe (Status.RENEWED to 2)
			result.files.single().warnings.filter { "timestamp server" in it || "TSA" in it } shouldBe
				listOf(added(alone).english())
			runs(2) shouldBe List(2) { listOf(Status.SKIPPED) to 0 }
		}
	}

	listOf(own, former).forEach { tsa ->
		val name = tsa.certificate.subjectX500Principal.name
		test("documents that an earlier version archived by the server cost one timestamp in all: $name") {
			val document = lab.stamped(withData, tsa, age = 2)
			renewal.of(document, own, beside = document) {
				runs(3) shouldBe listOf(
					listOf(Status.RENEWED, Status.SKIPPED) to 1,
					listOf(Status.SKIPPED, Status.SKIPPED) to 0,
					listOf(Status.SKIPPED, Status.SKIPPED) to 0,
				)
			}
		}
	}

	listOf<Triple<String, List<TestPki.Leaf>, () -> ByteArray>>(
		Triple("its own timestamp is due", listOf(expiring)) { lab.stamped(withData, expiring, age = 1) },
		Triple("the second one by it is due", listOf(expiring, own)) { lab.stamped(archived, expiring, age = 1) },
		Triple("a new signature is above its timestamp", listOf(own)) {
			lab.signed(second, signing, age = 1, document = archived)
		},
		Triple("its timestamp is between two signatures at B-T", listOf(own)) {
			lab.signed(second, signing, age = 1, document = lab.stamped(timestamped, own, age = 3))
		},
		Triple("a strange timestamp is above its own", listOf(strange, own)) {
			lab.stamped(archived, strange, age = 1)
		},
	).forEach { (what, over, document) ->
		test("a document that the server archived before gets one more timestamp by it, and then none: $what") {
			renewal.of(timestamped, own, beside = document()) {
				val (taught, _) = extend()
				file.writeBytes(taught.shouldBeRight().outputBytes)

				val runs = List(3) { renew() }

				runs.map { (result, asked) -> result.files.map { it.status } to asked } shouldBe listOf(
					listOf(Status.SKIPPED, Status.RENEWED) to 1,
					listOf(Status.SKIPPED, Status.SKIPPED) to 0,
					listOf(Status.SKIPPED, Status.SKIPPED) to 0,
				)
				runs.map { (result, _) -> result.newlyLostSignatures } shouldBe listOf(0, 0, 0)
				runs.first().first.files.last().warnings shouldBe
					(over.map { warning(MessageKey.WARNING_TIMESTAMP_PASSED_OVER, it) } + added(own))
						.map { it.english() }
				later(file.resolveSibling("later.pdf").readBytes(), isOwnTrusted = true).values.toSet() shouldBe
					setOf(Indication.TOTAL_PASSED)
			}
		}
	}

	test("old revocation data is replaced and sealed in one run when no other server timestamped the signature") {
		val document = lab.withRevocationData(
			lab.stamped(lab.signed(first, age = 5), alone, age = 3), listOf(lab.revocationList(signers, age = 4)),
		)
		renewal.of(timestamped, alone, beside = document) {
			file.writeBytes(extend().first.shouldBeRight().outputBytes)

			runs(3) shouldBe listOf(
				listOf(Status.SKIPPED, Status.RENEWED) to 2,
				listOf(Status.SKIPPED, Status.SKIPPED) to 0,
				listOf(Status.SKIPPED, Status.SKIPPED) to 0,
			)
		}
	}

	mapOf("a little more than there is" to 100, "more than there ever will be" to 1_000_000).forEach { (what, more) ->
		test("a strange timestamp does not pass for one by the server when it claims to cover $what") {
			renewal.of(lab.stamped(withData, strange, age = 1).withClaimedLength(more), own) {
				val runs = List(3) { renew() }

				runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
					listOf(Status.RENEWED to 1, Status.SKIPPED to 0, Status.SKIPPED to 0)
				val broken = LocalizableText.of(MessageKey.WARNING_TIMESTAMP_BROKEN, "1 timestamp").english()
				val (passedOver, counted) =
					listOf(MessageKey.WARNING_TIMESTAMP_PASSED_OVER, MessageKey.WARNING_TIMESTAMP_SERVER_UNTRUSTED)
						.map { key -> listOf(strange, own).map { warning(key, it).english() } }
				runs.first().first.files.single().warnings.filter { it in passedOver + counted + broken } shouldBe
					listOf(broken, counted.last())

				file.writeBytes(lab.stamped(archived, strange, age = 1))
				inspect().level shouldBe PADES_BASELINE_LT
			}
		}
	}

	test("the timestamp of a server that is configured no longer is passed over like any other") {
		val kept = tempdir()
		renewal.of(timestamped, own, kept = kept) {
			runs(2) shouldBe listOf(listOf(Status.RENEWED) to 1, listOf(Status.SKIPPED) to 0)
			FileRenewalCheckCache(File(kept, "renewal-check-cache.json").toPath()).get(file.absolutePath).shouldBeNull()

			renewal.of(file.readBytes(), strange, kept = kept) {
				val runs = List(3) { renew() }

				runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
					listOf(Status.RENEWED to 1, Status.SKIPPED to 0, Status.SKIPPED to 0)
				runs.first().first.files.single().warnings shouldBe
					listOf(warning(MessageKey.WARNING_TIMESTAMP_PASSED_OVER, own), added(strange)).map { it.english() }
			}
		}
	}

	test("a run asks for one timestamp at most, not for one for each document, when it cannot keep the server") {
		renewal.of(archived, own, beside = archived, remembersServers = false) {
			runs(3) shouldBe List(3) { listOf(Status.RENEWED, Status.SKIPPED) to 1 }
		}
	}

	test("two jobs that renew one document by a server each take the timestamps of the other for their own") {
		renewal.of(withData, own, rival = strange) {
			val runs = List(3) { renewInAllJobs() }

			runs.map { (jobs, asked) -> jobs.flatMap { it.files }.map { it.status } to asked } shouldBe listOf(
				listOf(Status.RENEWED, Status.RENEWED) to 2,
				listOf(Status.SKIPPED, Status.SKIPPED) to 0,
				listOf(Status.SKIPPED, Status.SKIPPED) to 0,
			)
		}
	}

	test("the dialog of an extension counts the newest timestamp of a document when it is by the server") {
		renewal.of(archived, own) {
			inspect().level shouldBe PADES_BASELINE_LT
			extend().first.shouldBeRight()

			inspect().level shouldBe PADES_BASELINE_LTA
			file.writeBytes(lab.stamped(archived, strange, age = 1))
			inspect().level shouldBe PADES_BASELINE_LT
		}
	}

	test("a trusted server that a document makes look untrusted gives it one timestamp, and no more") {
		val middle = lab.authority("Middle CA", servers)
		lab.published["/middle.crt"] = middle.certificate.encoded
		val lone = lab.withoutIssuers(
			lab.certificate("Lone Server", middle, timeStamping = true, issuerPath = "/middle.crt"),
		)
		val written = lab.copiesBy(strangers, middle).single().certificate
		renewal.of(lab.stamped(timestamped, strange, age = 3).withAnotherCertificate(written), lone) {
			val runs = List(3) { renew() }

			runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
				listOf(Status.RENEWED to 1, Status.SKIPPED to 0, Status.SKIPPED to 0)
			runs.first().first.files.single().warnings shouldBe
				listOf(warning(MessageKey.WARNING_TIMESTAMP_PASSED_OVER, strange), added(lone)).map { it.english() }
		}
	}

	test("nothing is said of a server that somebody trusts, and nothing is kept of it") {
		val kept = tempdir()
		trusting.of(timestamped, own, kept = kept) {
			val (result, asked) = renew()

			result.files.single().let { it.status to it.warnings } shouldBe (Status.RENEWED to emptyList())
			asked shouldBe 1
			kept.listFiles().orEmpty().map { it.name }.filter { it == FileRenewalCheckCache.SERVER_FILE_NAME }
				.shouldBeEmpty()
		}
	}
})
