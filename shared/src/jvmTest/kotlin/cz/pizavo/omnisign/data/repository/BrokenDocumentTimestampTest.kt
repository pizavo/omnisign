package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.service.FileRenewalCheckCache
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.ANY
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.TSA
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
import cz.pizavo.omnisign.e2e.TestPki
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
import java.io.File
import java.security.KeyPair
import java.security.cert.CertificateFactory
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that a document timestamp that does not verify counts for nothing, although it names a server that the user
 * trusts: a renewal and an extension bring the document to B-LTA as if the timestamp were not there, warn of it once
 * and leave it in the file as it is. Anybody can put one on a document ([brokenTimestamps]), and DSS would take the
 * document for archived. One that would verify in the extended document ([withEarlyTimestamp]) does not either, nor one
 * that lacks the certificate of its server while nobody has that, whatever it names and whatever comes to light later.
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
	 * It trusts what [renewal] trusts and [more], and has nothing but the document to go by.
	 */
	fun later(document: ByteArray, vararg more: TestPki.Leaf): Map<String, Indication> =
		lab.verdictsAt(lab.day(100), document, trusted.map { (authority) -> authority } + more)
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

	val strange = lab.certificate("Strange Timestamp Server", strangers, timeStamping = true)
	val unknown = lab.certificate("Unknown Timestamp Server", servers, timeStamping = true)

	/** [document] with a timestamp by [owner] of [age] days ago that came without its certificate. */
	fun certless(document: ByteArray, owner: TestPki.Leaf, age: Int = 3): ByteArray =
		lab.stamped(document, owner, age, alone = true).withoutCertificates()

	/** A certificate that somebody else wrote with the name and the number of that of [owner], for this [key]. */
	fun copyOf(owner: TestPki.Leaf, key: KeyPair = lab.newKey()): TestPki.Leaf = lab.certificate(
		"Timestamp Server", lab.authority("Timestamp CA"), timeStamping = true, until = lab.day(290), key = key,
		serialNumber = owner.certificate.serialNumber,
	)

	/** [document] with these certificates in front of the others in its validation data. */
	fun withPlanted(document: ByteArray, vararg planted: TestPki.Leaf): ByteArray =
		document.withValidationData("Certs", *planted.map { it.certificate.encoded }.toTypedArray())

	/** What an authority publishes the certificates of [owners] as. */
	fun published(vararg owners: TestPki.Leaf): ByteArray =
		CertificateFactory.getInstance("X.509").generateCertPath(owners.map { it.certificate }).getEncoded("PKCS7")

	/**
	 * Check that a check, an inspection, three runs, and an extension by hand to B-LTA, or to B-LT with runs after
	 * it, make of [document] with a timestamp what they make of the document [without] it: the level, what the renewal
	 * needs, how many timestamps are asked for, and what DSS says 100 days from now. Only an extension warns of
	 * [warned].
	 */
	suspend fun countsForNothing(
		document: ByteArray,
		without: ByteArray,
		warned: List<LocalizableText> = listOf(broken()),
	) {
		/** What becomes of [made], and what an extension says of timestamps. */
		suspend fun course(made: ByteArray): Pair<List<Any?>, List<LocalizableText>?> {
			val found = mutableListOf<Any?>()
			var said: List<LocalizableText>? = null
			var refreshed: ByteArray? = null
			renewal.of(made, server) {
				found.add(inspect().copy(hasDocumentTimestamp = true))
				found.add(assess())
				val (extended, asked) = extend()
				said = extended.getOrNull()?.saidOfTimestamps()
				found.add(asked)
				found.add(
					extended.fold(
						{ it.shouldBeInstanceOf<ArchivingError.ExtensionFailed>().text },
						{ it.achievedLevel to later(it.outputBytes) },
					),
				)
				found.add(outcomes())
				found.add(later(file.readBytes()))
			}
			renewal.of(made, server) { refreshed = extend(PADES_BASELINE_LT).first.getOrNull()?.outputBytes }
			refreshed?.let {
				renewal.of(it, server) {
					found.add(outcomes())
					found.add(later(file.readBytes()))
				}
			}
			return found to said
		}

		val (expected, unsaid) = course(without)
		val (found, said) = course(document)
		found shouldBe expected
		said shouldBe if (unsaid == null) null else warned
	}

	val unjudged = mapOf<String, (ByteArray) -> ByteArray>(
		"by a server whose certificate nobody has" to { certless(it, unknown) },
		"by a server that nobody trusts" to { certless(it, strange) },
		"that names the configured server, whose certificate only an extension brings" to
			{ lab.withMisnamedTimestamp(it, server, age = 3) },
		"that names an authority" to { lab.withMisnamedTimestamp(it, servers, age = 3) },
		"that names an authority nobody trusts" to { lab.withMisnamedTimestamp(it, strangers, age = 3) },
	)
	val alone by lazy { lab.signed(expired, age = 5) }

	mapOf<String, () -> ByteArray>(
		"a signature without a timestamp" to { lab.signed(first, age = 5) },
		"a signature at B-T" to { timestamped },
		"a signature with its revocation data" to { withData },
		"an archive timestamp that is due" to { lab.stamped(withData, ending, age = 1) },
		"an archive timestamp that is not due" to { archived },
		"a signature that has expired" to { alone },
		"a signature that has expired beside another one" to
			{ lab.signed(first, signing, age = 5, document = alone) },
	).forEach { (name, document) ->
		test("a timestamp without the certificate of its server changes nothing while nobody has that: $name") {
			val without = document()
			unjudged.forEach { (kind, add) -> withClue(kind) { countsForNothing(add(without), without) } }
		}
	}

	test("nor does one that names a certificate which is only downloaded for the signature") {
		val issuing = lab.authority("Remote Signer CA", signers)
		lab.published[lab.listPath(issuing)] = lab.revocationList(issuing, age = 1)
		val listed = lab.certificate("Listed Timestamp Server", servers, timeStamping = true)
		lab.published["/issuing.p7c"] = published(issuing, listed)
		val document = lab.signed(
			lab.withoutIssuers(
				lab.certificate("R Remote", issuing, issuerPath = "/issuing.p7c", until = lab.day(40)),
			),
			age = 5,
		)

		countsForNothing(lab.withMisnamedTimestamp(document, listed, age = 3), document)
		renewal.of(document, server) { extend().second shouldBe 2 }
	}

	test("nor does one that names the certificate of a timestamp in what the signature signs") {
		val early = lab.certificate("Early Timestamp Server", servers, timeStamping = true)
		val document = lab.withRevocationData(
			lab.signedAfterTimestamp(first, early, signing, age = 5),
			listOf(signers, servers).map { lab.revocationList(it, age = 1) },
		)

		countsForNothing(lab.withMisnamedTimestamp(document, early, age = 0), document)
		renewal.of(document, server) { outcomes(2) shouldBe listOf(Status.RENEWED to 1, Status.SKIPPED to 0) }
	}

	test("nor does one of whose certificate the document holds a copy with another key") {
		listOf(timestamped, withData, alone).forEach {
			val document = withPlanted(it, copyOf(unknown))
			countsForNothing(certless(document, unknown), document)
		}
	}

	test("nor does one of whose certificate the document holds a copy with the same key, as nobody trusts that") {
		listOf(timestamped, withData).forEach {
			val document = withPlanted(it, copyOf(unknown, lab.keyOf(unknown)))
			countsForNothing(certless(document, unknown), document, warned = emptyList())
		}
	}

	test("nor does one whose certificate comes with the revocation data that replaces old data in the document") {
		val unlisted = owners.getValue("another trusted server without revocation data")
		val partner = lab.certificate("Q Partner", partners, ocspPath = "/partner", until = lab.day(40))
		lab.published["/partner"] = lab.ocspResponse(partner, partners, partners, alongside = listOf(unlisted))
		val lists = listOf(signers to 1, servers to 1, partners to 6)
			.map { (authority, age) -> lab.revocationList(authority, age) }
		val signed = lab.signed(partner, signing, age = 4, document = lab.stamped(withData, ending, age = 1))
		val outdated = lab.withRevocationData(signed, lists)

		countsForNothing(certless(outdated, unlisted, age = 0), outdated)
		listOf(outdated to 1, lab.signed(expired, age = 3, document = outdated) to 2).forEach { (document, asks) ->
			renewal.of(certless(document, unlisted, age = 0), server) {
				assess().reason shouldBe RenewalReason.LT_REFRESH_NEEDED
				outcomes() shouldBe listOf(Status.RENEWED to asks, Status.SKIPPED to 0, Status.SKIPPED to 0)
			}
		}
	}

	test("a document is judged and extended in one go, however many certificates come to light in that") {
		val between = lab.authority("Remote Timestamp CA", servers)
		val late = List(5) { lab.certificate("Late Timestamp Server $it", strangers, timeStamping = true) }
		lab.published["/between.p7c"] = published(between, *late.toTypedArray())
		val remote = lab.withoutIssuers(
			lab.certificate(
				"Remote Timestamp Server", between, timeStamping = true, issuerPath = "/between.p7c",
				until = lab.day(20),
			),
		)
		val document = lab.stamped(withData, remote, age = 1)
		val misnaming = late.fold(document) { made, owner -> lab.withMisnamedTimestamp(made, owner) }

		/** What [countsForNothing] checks, and how often the certificates are downloaded for it. */
		suspend fun downloads(checked: ByteArray, warned: List<LocalizableText>): Int {
			val before = lab.requests.count { it == "/between.p7c" }
			countsForNothing(checked, document, warned)
			return lab.requests.count { it == "/between.p7c" } - before
		}

		downloads(misnaming, listOf(broken("5 timestamps"))) shouldBe downloads(document, emptyList())
	}

	test("one renewal is enough for a document with a timestamp whose certificate nobody has, and it warns of that") {
		renewal.of(certless(withData, unknown), server) {
			val runs = List(3) { renew() }

			runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
				listOf(Status.RENEWED to 1, Status.SKIPPED to 0, Status.SKIPPED to 0)
			runs.map { (result, _) -> result.files.single().warnings.count { it == broken().english() } } shouldBe
				listOf(1, 0, 0)
			later(file.readBytes()) shouldBe mapOf("A First" to Indication.TOTAL_PASSED)
		}
	}

	mapOf<String, Pair<Int, () -> ByteArray>>(
		"a signature without a timestamp" to Pair(2) { lab.signed(first, age = 5) },
		"a signature at B-T" to Pair(1) { timestamped },
		"a signature with its revocation data" to Pair(1) { withData },
	).forEach { (name, case) ->
		val (asks, document) = case

		test("one renewal is enough when the extension brings the certificate of a genuine timestamp: $name") {
			renewal.of(certless(document(), server), server) {
				extend().first.shouldBeRight().let { it.achievedLevel to it.saidOfTimestamps() } shouldBe
					(PADES_BASELINE_LTA to listOf(broken()))

				outcomes() shouldBe listOf(Status.RENEWED to asks, Status.SKIPPED to 0, Status.SKIPPED to 0)
				later(file.readBytes()) shouldBe mapOf("A First" to Indication.TOTAL_PASSED)
			}
		}
	}

	test("one by a server that nobody trusts is passed over although only the extension brings the certificate") {
		val asked = lab.certificate("C Asked", signers, ocspPath = "/asked", until = lab.day(40))
		lab.published["/asked"] = lab.ocspResponse(asked, signers, signers, alongside = listOf(strange))
		renewal.of(certless(lab.signed(asked, signing, age = 5), strange), server) {
			val result = extend().first.shouldBeRight()

			result.achievedLevel shouldBe PADES_BASELINE_LTA
			result.saidOfTimestamps() shouldBe listOf(broken())
			later(result.outputBytes) shouldBe mapOf("C Asked" to Indication.TOTAL_PASSED)
			outcomes() shouldBe listOf(Status.RENEWED to 1, Status.SKIPPED to 0, Status.SKIPPED to 0)
			later(file.readBytes()) shouldBe mapOf("C Asked" to Indication.TOTAL_PASSED)
		}
	}

	/** At B-LT, with the certificate of [server], which timestamped the signature, in it. */
	val dated by lazy {
		val lists = listOf(signers, servers).map { lab.revocationList(it, age = 1) }
		lab.withRevocationData(lab.signed(first, server, age = 5), lists)
	}
	val trusting = LabRenewal(lab, { tempdir() }, *trusted, server to TSA)

	test("a timestamp that the configured server gives without its certificate is refused while nobody has that") {
		listOf(lab.signed(first, age = 5), timestamped, withData).forEach { document ->
			renewal.of(document, server, bringsCertificates = false) {
				extend().first.shouldBeLeft().shouldBeInstanceOf<ArchivingError.TimestampFailed>()
					.text.shouldBeInstanceOf<LocalizableText.Keyed>().key shouldBe MessageKey.TIMESTAMP_NOT_VERIFIED
				outcomes(1).single().first shouldBe Status.ERROR
				file.readBytes() shouldBe document
			}
		}
	}

	mapOf(
		"the document holds that" to Pair(renewal) { dated },
		"the user trusts that" to Pair(trusting) { withData },
	).forEach { (name, case) ->
		val (course, document) = case

		test("a timestamp that the configured server gives without its certificate is taken when $name") {
			course.of(document(), server, bringsCertificates = false) {
				extend().first.shouldBeRight().let { it.achievedLevel to it.saidOfTimestamps() } shouldBe
					(PADES_BASELINE_LTA to emptyList())
				outcomes() shouldBe listOf(Status.RENEWED to 1, Status.SKIPPED to 0, Status.SKIPPED to 0)
				later(file.readBytes(), server) shouldBe mapOf("A First" to Indication.TOTAL_PASSED)
			}
		}
	}

	test("a timestamp that the configured server gives without its certificate is refused when it was not signed so") {
		renewal.of(dated, confused, bringsCertificates = false) {
			extend().first.shouldBeLeft().shouldBeInstanceOf<ArchivingError.TimestampFailed>()
				.text.shouldBeInstanceOf<LocalizableText.Keyed>().key shouldBe MessageKey.TIMESTAMP_NOT_VERIFIED
			outcomes(1) shouldBe listOf(Status.ERROR to 1)
			file.readBytes() shouldBe dated
		}
	}

	/** What a document can hold of [owner], once with nothing but its certificate, and with a [copyOf] that too. */
	fun held(owner: TestPki.Leaf): Map<String, () -> ByteArray> = mapOf(
		"its certificate" to { withPlanted(withData, owner) },
		"a copy of its certificate before it" to { withPlanted(withData, copyOf(owner), owner) },
		"a copy of its certificate after it" to { withPlanted(withData, owner, copyOf(owner)) },
	)

	held(server).forEach { (name, document) ->
		test("a genuine timestamp counts without its certificate while the document holds $name") {
			val sealed = certless(document(), server, age = 0)
			renewal.of(sealed, server) {
				inspect().level shouldBe PADES_BASELINE_LTA
				outcomes() shouldBe List(3) { Status.SKIPPED to 0 }
				file.readBytes() shouldBe sealed
				extend().first.shouldBeRight().saidOfTimestamps().shouldBeEmpty()
			}
		}
	}

	held(ending).forEach { (name, document) ->
		test("a genuine timestamp without its certificate is due when that expires, while the document holds $name") {
			renewal.of(certless(document(), ending, age = 0), server) {
				val assessed = assess()

				assessed.reason shouldBe RenewalReason.TIMESTAMP_EXPIRING
				assessed.dueAt.shouldNotBeNull().toEpochMilliseconds() / 1000 shouldBe
					ending.certificate.notAfter.time / 1000
				outcomes(2) shouldBe listOf(Status.RENEWED to 1, Status.SKIPPED to 0)
			}
		}
	}

	/** Renews one file for a user who trusts [more], by what the runs before kept of it in the same [folder]. */
	fun again(folder: File, vararg more: Pair<TestPki.Leaf, TrustedCertificateType>) =
		LabRenewal(lab, { folder }, *trusted, *more)

	mapOf<String, Pair<Status, () -> ByteArray>>(
		"a signature that has expired" to Pair(Status.UNRECOVERABLE) { alone },
		"a document that needs nothing" to Pair(Status.SKIPPED) { archived },
	).forEach { (name, case) ->
		val (status, document) = case

		test("a verdict is kept unless a timestamp lacks its certificate, which the user may trust later: $name") {
			val judged = kinds + mapOf<String, (ByteArray) -> ByteArray>(
				"none" to { it },
				"made for something else, without a certificate" to
					{ kinds.getValue("made for something else")(it).withoutCertificates() },
			)
			val missing = unjudged.filterKeys { it.startsWith("by a server") }

			(judged + missing).forEach { (kind, add) ->
				val folder = tempdir()
				again(folder).of(add(document()), server) {
					withClue(kind) {
						outcomes(1) shouldBe listOf(status to 0)
						val cache = FileRenewalCheckCache(File(folder, "renewal-check-cache.json").toPath())
						(cache.get(file.absolutePath) == null) shouldBe (kind in missing)
					}
				}
			}
		}
	}

	test("a signature that has expired is saved by a genuine timestamp once the user trusts its certificate") {
		val folder = tempdir()
		val document = certless(alone, unknown, age = 4)
		again(folder).of(document, server) {
			file.setLastModified(0)
			extend().first.shouldBeLeft()
			outcomes(1) shouldBe listOf(Status.UNRECOVERABLE to 0)
		}
		again(folder, unknown to TSA).of(document, server) {
			file.setLastModified(0)
			extend().first.shouldBeRight().let { later(it.outputBytes, unknown) } shouldBe
				mapOf("E Expired" to Indication.TOTAL_PASSED)
			outcomes() shouldBe listOf(Status.RENEWED to 1, Status.SKIPPED to 0, Status.SKIPPED to 0)
			later(file.readBytes(), unknown) shouldBe mapOf("E Expired" to Indication.TOTAL_PASSED)
		}
	}

	test("a document that only such a timestamp could save is not given up while a trusted list is missing") {
		val missing = lab.url("/nothing")
		val document = certless(alone, unknown, age = 4)
		renewal.of(document, server, trustedList = missing) {
			val runs = List(2) { renew() }

			runs.map { (result, asked) -> result.files.single().status to asked } shouldBe List(2) { Status.ERROR to 0 }
			val error = check().shouldBeLeft().shouldBeInstanceOf<ArchivingError.RenewalStatusUndeterminable>()
			val details = error.details.shouldNotBeNull()
			details shouldContain "without the certificate of its server, which may be in a trusted list that could not"
			details shouldContain "Could not refresh"
			file.readBytes() shouldBe document
		}
		again(tempdir(), unknown to TSA).of(document, server, trustedList = missing) {
			outcomes(1) shouldBe listOf(Status.RENEWED to 1)
		}
	}

	test("nor is any document called undecided that no missing trusted list could save") {
		val missing = lab.url("/nothing")
		val judged = lab.withMisnamedTimestamp(withPlanted(alone, server), server, age = 4)
		listOf(alone, judged).forEach { document ->
			renewal.of(document, server, trustedList = missing) {
				outcomes(1) shouldBe listOf(Status.UNRECOVERABLE to 0)
			}
		}
		renewal.of(certless(timestamped, unknown), server, trustedList = missing) {
			outcomes(2) shouldBe listOf(Status.RENEWED to 1, Status.SKIPPED to 0)
		}
	}
})
