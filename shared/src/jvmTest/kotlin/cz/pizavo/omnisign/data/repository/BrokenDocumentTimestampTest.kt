package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.ANY
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.TimestampFailureKind
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus.Status
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import eu.europa.esig.dss.enumerations.Indication
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that a document timestamp that does not verify counts for nothing, although it names a server that the user
 * trusts: a renewal and an extension bring the document to B-LTA as if the timestamp were not there, warn of it once
 * and leave it in the file as it is. Anybody can put one on a document ([brokenTimestamps]), and DSS would take the
 * document for archived. One that would verify in the extended document ([withEarlyTimestamp]) does not either.
 *
 * Every run starts from the files that the one before left, as those of a scheduled renewal do, and the timestamp
 * server counts what it is asked for ([LabRenewal]). Whether a signature is protected is up to DSS's own validator, at
 * a time when the certificates of its signer and of the server that timestamped it have expired.
 * [TimestampHidingPdfObjectFactoryTest] is about what DSS sees of such a document, and [UntrustedDocumentTimestampTest]
 * about the timestamps that verify, but whose servers nobody trusts.
 */
class BrokenDocumentTimestampTest : FunSpec({

	timeout = 6.minutes.inWholeMilliseconds

	val lab = autoClose(RevocationLab { tempdir() })
	val signers = lab.authority("Signer CA")
	val servers = lab.authority("Timestamp CA")
	val others = lab.authority("Other Timestamp CA")
	val partners = lab.authority("Partner CA")
	val strangers = lab.authority("Strange CA")
	val trusted = arrayOf(signers to ANY, servers to ANY, others to ANY, partners to ANY)
	val server = lab.certificate("Timestamp Server", servers, timeStamping = true)
	val signing = lab.certificate("Signature Timestamp Server", servers, timeStamping = true, until = lab.day(60))
	val ending = lab.certificate("Ending Timestamp Server", servers, timeStamping = true, until = lab.day(20))
	val first = lab.certificate("A First", signers, until = lab.day(40))
	val second = lab.certificate("B Second", signers, until = lab.day(40))
	val expired = lab.certificate("E Expired", signers, until = lab.day(-2))
	val renewal = LabRenewal(lab, { tempdir() }, *trusted)
	val kinds = lab.brokenTimestamps(server)

	val timestamped by lazy { lab.signed(first, signing, age = 5) }
	val withData by lazy {
		lab.withRevocationData(timestamped, listOf(signers, servers).map { lab.revocationList(it, age = 1) })
	}
	val archived by lazy { lab.stamped(withData, server, age = 1) }

	/** The warning about [count] timestamps that do not verify. */
	fun broken(count: String = "1 timestamp"): LocalizableText =
		LocalizableText.of(MessageKey.WARNING_TIMESTAMP_BROKEN, count)

	/** What an extension said in this app's own words of the timestamps that do not verify. */
	fun ArchivingResult.saidOfTimestamps(): List<LocalizableText> = annotatedWarnings.map { it.summary }
		.filter { (it as? LocalizableText.Keyed)?.key == MessageKey.WARNING_TIMESTAMP_BROKEN }

	/** Whether [document] is [original] with something added at its end, so that all of the original is still in it. */
	fun extends(document: ByteArray, original: ByteArray): Boolean =
		document.size > original.size && document.copyOf(original.size).contentEquals(original)

	/**
	 * What DSS's own validator makes of the signatures in [document] 100 days from now, by the names of their signers.
	 * It trusts what [renewal] trusts, and has nothing but the document to go by.
	 */
	fun later(document: ByteArray): Map<String, Indication> =
		lab.verdictsAt(lab.day(100), document, trusted.map { (authority) -> authority })
			.mapValues { (_, found) -> found.first }

	/** What the next [count] runs do with the document, and how many timestamps each asks for. */
	suspend fun LabRenewal.Course.outcomes(count: Int = 3): List<Pair<Status, Int>> =
		List(count) { renew() }.map { (result, asked) -> result.files.single().status to asked }

	/** A document that needs [asks] timestamps for B-LTA, for [reason]. */
	data class Case(val name: String, val reason: RenewalReason, val asks: Int, val document: () -> ByteArray)

	val cases = listOf(
		Case("a signature without a timestamp", RenewalReason.BELOW_LT, 2) { lab.signed(first) },
		Case("a signature at B-T", RenewalReason.BELOW_LT, 1) { timestamped },
		Case("a signature with its revocation data", RenewalReason.LT_NOT_SEALED, 1) { withData },
		Case("an archive timestamp that is due", RenewalReason.TIMESTAMP_EXPIRING, 1) {
			lab.stamped(withData, ending, age = 1)
		},
	)

	cases.forEach { case ->
		kinds.forEach { (kind, add) ->
			test("one renewal archives the document, and the next ones leave it alone: ${case.name}, one $kind") {
				val document = add(case.document())
				renewal.of(document, server) {
					assess().let { it.need to it.reason } shouldBe (RenewalNeed.NEEDED to case.reason)

					val runs = List(3) { renew() }

					val rows = runs.map { (result, _) -> result.files.single() }
					withClue(rows) {
						rows.map { it.status } shouldBe listOf(Status.RENEWED, Status.SKIPPED, Status.SKIPPED)
						rows.map { row -> row.warnings.count { it == broken().english() } } shouldBe listOf(1, 0, 0)
					}
					runs.map { (_, asked) -> asked } shouldBe listOf(case.asks, 0, 0)
					runs.sumOf { (result, _) -> result.newlyLostSignatures } shouldBe 0
					extends(file.readBytes(), document) shouldBe true
					later(file.readBytes()) shouldBe mapOf("A First" to Indication.TOTAL_PASSED)
				}
			}
		}

		test("an extension by hand reaches its level, and warns of such timestamps: ${case.name}") {
			kinds.forEach { (kind, add) ->
				val document = add(case.document())
				renewal.of(document, server) {
					withClue(kind) {
						val (extended, asked) = extend()

						val result = extended.shouldBeRight()
						result.achievedLevel shouldBe PADES_BASELINE_LTA
						asked shouldBe case.asks
						result.saidOfTimestamps() shouldBe listOf(broken())
						extends(result.outputBytes, document) shouldBe true
					}
				}
			}
		}
	}

	mapOf(
		"below B-T to B-T" to Triple(PADES_BASELINE_T, 1) { lab.signed(first) },
		"below B-T to B-LT" to Triple(PADES_BASELINE_LT, 1) { lab.signed(first) },
		"at B-T to B-LT" to Triple(PADES_BASELINE_LT, 0) { timestamped },
		"at B-LT to B-LT" to Triple(PADES_BASELINE_LT, 0) { withData },
	).forEach { (name, case) ->
		test("such a timestamp does not raise the level of a document that is extended by hand: $name") {
			val (level, asks, document) = case
			kinds.forEach { (kind, add) ->
				renewal.of(add(document()), server) {
					withClue(kind) {
						val (extended, asked) = extend(level)

						extended.shouldBeRight().let { it.achievedLevel to it.saidOfTimestamps() } shouldBe
							(level to listOf(broken()))
						asked shouldBe asks
					}
				}
			}
		}
	}

	test("the dialog of an extension names the level without them, and that there is a document timestamp") {
		val levels = listOf(
			lab.signed(first) to SignatureLevel.PADES_BASELINE_B,
			timestamped to PADES_BASELINE_T,
			withData to PADES_BASELINE_LT,
			archived to PADES_BASELINE_LTA,
		)
		levels.forEach { (document, level) ->
			kinds.forEach { (kind, add) ->
				renewal.of(add(document), server) {
					withClue(kind) { inspect().let { it.level to it.hasDocumentTimestamp } shouldBe (level to true) }
				}
			}
		}
	}

	test("an archived document that is not due stays as it is, with such a timestamp above or below the other one") {
		kinds.forEach { (kind, add) ->
			listOf(add(archived), lab.stamped(add(withData), server, age = 1)).forEach { document ->
				renewal.of(document, server) {
					withClue(kind) {
						outcomes() shouldBe List(3) { Status.SKIPPED to 0 }
						file.readBytes() shouldBe document
						inspect().level shouldBe PADES_BASELINE_LTA
					}
				}
			}
		}
	}

	test("the warning counts all of them") {
		renewal.of(kinds.values.fold(withData) { document, add -> add(document) }, server) {
			extend().first.shouldBeRight().saidOfTimestamps() shouldBe listOf(broken("4 timestamps"))
			outcomes(2) shouldBe listOf(Status.RENEWED to 1, Status.SKIPPED to 0)
		}
	}

	test("one that came without the certificate of its server counts, as the document can hold that certificate") {
		renewal.of(lab.stamped(archived, server, age = 0).withoutCertificates(), server) {
			outcomes(2) shouldBe List(2) { Status.SKIPPED to 0 }
			extend().first.shouldBeRight().saidOfTimestamps().shouldBeEmpty()
		}
	}

	test("a signature whose certificate has expired is lost, whatever such a timestamp says of its age") {
		val alone = lab.signed(expired, age = 5)
		val beside = lab.signed(first, signing, age = 5, document = alone)

		/** What the check finds in [document], and what two runs do with it. */
		suspend fun course(document: ByteArray): List<Any?> {
			val steps = mutableListOf<Any?>()
			renewal.of(document, server) {
				steps.add(assess().let { Triple(it.need, it.reason, it.lostSignatures.map { lost -> lost.signer }) })
				List(2) { renew() }.mapTo(steps) { (result, asked) ->
					Triple(result.files.single().status, asked, result.newlyLostSignatures)
				}
			}
			return steps
		}

		listOf(alone, beside).forEach { document ->
			val without = course(document)
			lab.brokenTimestamps(server, age = 4).forEach { (kind, add) ->
				withClue(kind) { course(add(document)) shouldBe without }
			}
		}
		course(beside).first() shouldBe Triple(RenewalNeed.NEEDED, RenewalReason.BELOW_LT, listOf("E Expired"))
	}

	test("revocation data that came after a timestamp is not sealed by it, whatever another one claims to cover") {
		val claiming = kinds.getValue("made for no data")(lab.signed(first, age = 5))
		val lists = listOf(signers, servers).map { lab.revocationList(it, age = 1) }
		renewal.of(lab.withRevocationData(lab.stamped(claiming, server, age = 3), lists), server) {
			inspect().level shouldBe PADES_BASELINE_LT
			assess().let { it.need to it.reason } shouldBe (RenewalNeed.NEEDED to RenewalReason.LT_NOT_SEALED)
			outcomes() shouldBe listOf(Status.RENEWED to 1, Status.SKIPPED to 0, Status.SKIPPED to 0)
			later(file.readBytes()) shouldBe mapOf("A First" to Indication.TOTAL_PASSED)
		}
	}

	val owners = mapOf(
		"the configured server" to server,
		"another trusted server without revocation data" to
			lab.certificate("Other Timestamp Server", others, timeStamping = true, listed = false),
		"a server that nobody trusts" to lab.certificate("Strange Timestamp Server", strangers, timeStamping = true),
	)

	owners.forEach { (name, owner) ->
		cases.forEach { case ->
			test("one that covers what an extension usually adds first counts for nothing: ${case.name}, by $name") {
				val document = lab.withEarlyTimestamp(case.document(), owner, "\r\n")
				renewal.of(document, server) {
					val (extended, asked) = extend()
					extended.shouldBeRight().achievedLevel shouldBe PADES_BASELINE_LTA
					extended.shouldBeRight().saidOfTimestamps() shouldBe listOf(broken())
					asked shouldBe case.asks

					outcomes(2) shouldBe listOf(Status.RENEWED to case.asks, Status.SKIPPED to 0)
					extends(file.readBytes(), document) shouldBe true
					later(file.readBytes()) shouldBe mapOf("A First" to Indication.TOTAL_PASSED)
				}
			}
		}
	}

	test("old revocation data of a signature is replaced before it is sealed, whatever such timestamp is in the way") {
		val partner = lab.certificate("P Partner", partners, until = lab.day(40))
		val lists = listOf(signers to 1, servers to 1, partners to 6)
			.map { (authority, age) -> lab.revocationList(authority, age) }
		val signed = lab.signed(partner, signing, age = 4, document = lab.stamped(withData, ending, age = 1))
		val outdated = lab.signed(expired, age = 3, document = lab.withRevocationData(signed, lists))
		val early = owners.map { (name, owner) -> name to lab.withEarlyTimestamp(outdated, owner, "\r\n") }

		val documents = early + kinds.map { (kind, add) -> kind to add(outdated) } + ("none" to outdated)

		documents.forEach { (name, document) ->
			renewal.of(document, server) {
				withClue(name) {
					assess().let { it.reason to it.lostSignatures.map { lost -> lost.signer } } shouldBe
						(RenewalReason.LT_REFRESH_NEEDED to listOf("E Expired"))
					outcomes(2) shouldBe listOf(Status.RENEWED to 2, Status.SKIPPED to 0)
				}
			}
		}
	}

	val confused = lab.under(servers, server.copy(privateKey = lab.newKey().private))

	test("a document stays as it is while the timestamps of the configured server do not verify") {
		val document = timestamped
		val kept = tempdir()
		renewal.of(document, confused, kept = kept) {
			val runs = List(2) { renew() }

			runs.map { (result, asked) -> result.files.single().status to asked } shouldBe List(2) { Status.ERROR to 1 }
			runs.first().first.files.single().message.shouldNotBeNull() shouldContain
				"returned a timestamp that does not verify, so the document was left as it was"
			file.readBytes() shouldBe document
		}
		renewal.of(document, server, kept = kept) {
			outcomes(2) shouldBe listOf(Status.RENEWED to 1, Status.SKIPPED to 0)
		}
	}

	listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { level ->
		test("an extension by hand to $level fails with a server whose timestamps do not verify") {
			listOf(lab.signed(first), kinds.getValue("made for something else")(lab.signed(first))).forEach {
				renewal.of(it, confused) {
					val error = extend(level).first.shouldBeLeft().shouldBeInstanceOf<ArchivingError.TimestampFailed>()

					error.kind shouldBe TimestampFailureKind.MALFORMED_RESPONSE
					val text = error.text.shouldBeInstanceOf<LocalizableText.Keyed>()
					text.key shouldBe MessageKey.TIMESTAMP_NOT_VERIFIED
					text.args.single() shouldContain "http://"
				}
			}
		}
	}

	test("a signature by somebody else above such a timestamp is archived with the others") {
		kinds.forEach { (kind, add) ->
			renewal.of(lab.signed(second, signing, age = 1, document = add(timestamped)), server) {
				withClue(kind) {
					outcomes(2) shouldBe listOf(Status.RENEWED to 1, Status.SKIPPED to 0)
					later(file.readBytes()) shouldBe
						mapOf("A First" to Indication.TOTAL_PASSED, "B Second" to Indication.TOTAL_PASSED)
				}
			}
		}
	}

	test("an extension without such a timestamp says nothing of any") {
		listOf(timestamped, withData).forEach { document ->
			renewal.of(document, server) { extend().first.shouldBeRight().saidOfTimestamps().shouldBeEmpty() }
		}
	}
})
