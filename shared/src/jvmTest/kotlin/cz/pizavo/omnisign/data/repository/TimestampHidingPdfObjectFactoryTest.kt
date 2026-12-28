package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.TimestampBinary
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.pdf.PDFSignatureService
import eu.europa.esig.dss.pdf.PdfDocDssRevision
import eu.europa.esig.dss.pdf.PdfDocTimestampRevision
import eu.europa.esig.dss.pdf.PdfSignatureRevision
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.x509.tsp.TSPSource
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies what DSS sees of a document through a [TimestampHidingPdfObjectFactory]: no document timestamp that does not
 * verify, and below the newest of the others only the validation data that was in the document when that was made. And
 * none that did not verify does after an extension of what it makes of the document
 * ([TimestampHidingPdfObjectFactory.readyToExtend]).
 */
class TimestampHidingPdfObjectFactoryTest : FunSpec({

	timeout = 2.minutes.inWholeMilliseconds

	val lab = autoClose(RevocationLab { tempdir() })
	val signers = lab.authority("Signer CA")
	val servers = lab.authority("Timestamp CA")
	val signer = lab.certificate("A Signer", signers)
	val server = lab.certificate("Timestamp Server", servers, timeStamping = true)
	val lists = listOf(signers, servers).map { lab.revocationList(it, age = 1) }
	val plain = PdfBoxNativeObjectFactory()
	val signed by lazy { lab.signed(signer, age = 5) }

	/** [document] with a timestamp by [server] and nothing else. */
	fun stamped(document: ByteArray): ByteArray =
		lab.timestamped(document, lab.timestampsBy(server, lab.day(-2)), alone = true)

	/** [document] with the revocation [lists] and all certificates that are in it. */
	fun withData(document: ByteArray, lists: List<ByteArray>): ByteArray =
		lab.withViewerData(document, *lists.toTypedArray())

	/** What DSS sees in [document] through [factory], the newest first. */
	fun seen(document: ByteArray, factory: IPdfObjFactory): List<PdfRevision> =
		factory.newPAdESSignatureService().getRevisions(InMemoryDocument(document), null)

	/** What these revisions are, the validation data with the number of the revocation lists in it. */
	fun List<PdfRevision>.told(): List<String> = map {
		when (it) {
			is PdfDocDssRevision -> "${it.dssDictionary.crLs.size} lists"
			is PdfDocTimestampRevision -> "timestamp"
			else -> "signature"
		}
	}

	/** The DSS identifiers of the timestamps among these revisions. */
	fun List<PdfRevision>.timestampIds(): List<String> =
		filterIsInstance<PdfDocTimestampRevision>().map { it.timestampToken.dssIdAsString }

	lab.brokenTimestamps(server).forEach { (name, add) ->
		test("a timestamp that does not verify is not seen, and told apart from those that do: $name") {
			val broken = add(signed)
			val ids = seen(broken, plain).timestampIds()

			listOf(broken to listOf("signature"), stamped(broken) to listOf("timestamp", "signature"))
				.forAll { (document, left) ->
					val factory = TimestampHidingPdfObjectFactory(plain)
					seen(document, factory).told() shouldBe left
					factory.broken shouldBe ids.toSet()
				}
		}
	}

	test("a timestamp that verifies is seen, also without the certificate of its server") {
		listOf(stamped(signed), stamped(signed).withoutCertificates()).forAll { document ->
			val factory = TimestampHidingPdfObjectFactory(plain)

			seen(document, factory).told() shouldBe listOf("timestamp", "signature")
			factory.broken.shouldBeEmpty()
		}
	}

	test("one that is to be hidden is not seen either, but not told of as one that does not verify") {
		val document = stamped(stamped(signed))
		val (newer, older) = seen(document, plain).timestampIds()

		listOf(newer to older, older to newer).forAll { (hidden, left) ->
			val factory = TimestampHidingPdfObjectFactory(plain, setOf(hidden))
			seen(document, factory).timestampIds() shouldBe listOf(left)
			factory.broken.shouldBeEmpty()
		}
	}

	test("those of all documents that were read with it are told of") {
		val factory = TimestampHidingPdfObjectFactory(plain)
		val documents = lab.brokenTimestamps(server).values.take(2).map { it(signed) } + signed

		documents.forEach { seen(it, factory) }

		factory.broken shouldBe documents.flatMap { seen(it, plain).timestampIds() }.toSet()
	}

	/** [document] with a timestamp on it that is none, as it holds the signature of [signed]. */
	fun withoutTimestamp(document: ByteArray): ByteArray {
		val signature = (seen(signed, plain).single() as PdfSignatureRevision).cms.derEncoded
		return lab.timestamped(document, TSPSource { _, _ -> TimestampBinary(signature) }, alone = true)
	}

	mapOf<String, Pair<List<String>, (ByteArray) -> ByteArray>>(
		"a timestamp" to Pair(emptyList(), ::stamped),
		"a signature" to Pair(listOf("signature")) { lab.signed(signer, document = it) },
		"something that DSS cannot read" to Pair(emptyList(), ::withoutTimestamp),
	).forEach { (name, case) ->
		val (left, sealed) = case

		/** [document] with something on it that claims to cover all that ever comes after it. */
		fun add(document: ByteArray): ByteArray = sealed(document).withClaimedLength(more = 1_000_000)

		test("data that came after a timestamp does not stand below it for what claims to cover it: $name") {
			listOf(signed to listOf("signature"), stamped(signed) to listOf("timestamp", "signature"))
				.forAll { (claimed, below) ->
					val document = withData(stamped(add(claimed)), lists)

					seen(document, plain).told().dropWhile { it != "timestamp" } shouldContain "2 lists"
					seen(document, TimestampHidingPdfObjectFactory(plain)).told() shouldBe
						listOf("2 lists", "timestamp") + left + below
				}
		}

		test("data that a timestamp covers stays below it, and what came later does not: $name") {
			val document = withData(stamped(add(withData(signed, lists.take(1)))), lists)

			seen(document, plain).told().dropWhile { it != "timestamp" } shouldContain "2 lists"
			seen(document, TimestampHidingPdfObjectFactory(plain)).told().distinct() shouldBe
				listOf("2 lists", "timestamp", "1 lists", "signature")
		}
	}

	test("nor does it when the claim ends within that data") {
		val claiming = stamped(signed)
		val covered = stamped(claiming)
		val documents = (covered.size..withData(covered, lists).size step 200).map { end ->
			withData(stamped(claiming.withClaimedLength(more = end - claiming.size)), lists)
		}

		documents.map { seen(it, plain).told() }.toSet() shouldBe setOf(
			listOf("2 lists", "timestamp", "timestamp", "signature"),
			listOf("2 lists", "timestamp", "timestamp", "2 lists", "signature"),
		)
		documents.forAll { document ->
			seen(document, TimestampHidingPdfObjectFactory(plain)).told() shouldBe
				listOf("2 lists", "timestamp", "signature")
		}
	}

	/** [plain] with services that hand each document they are to read to [read] first. */
	fun reading(read: (DSSDocument) -> Unit): IPdfObjFactory = object : IPdfObjFactory by plain {
		override fun newPAdESSignatureService(): PDFSignatureService {
			val service = plain.newPAdESSignatureService()
			return object : PDFSignatureService by service {
				override fun getRevisions(document: DSSDocument, pwd: CharArray?): List<PdfRevision> {
					read(document)
					return service.getRevisions(document, pwd)
				}
			}
		}
	}

	test("a document without such claims is seen as it is, and only read again with data above and below a timestamp") {
		val held = withData(signed, lists.take(1))
		val renewed = withData(stamped(held), lists)

		listOf(
			signed to 1, stamped(signed) to 1, held to 1, stamped(held) to 1,
			withData(stamped(signed), lists) to 1, renewed to 2, stamped(renewed) to 1,
		).forEach { (document, times) ->
			var reads = 0
			val left = seen(document, TimestampHidingPdfObjectFactory(reading { reads++ })).told()

			withClue(left) {
				left shouldBe seen(document, plain).told()
				reads shouldBe times
			}
		}
	}

	test("the data stays where DSS puts it when the document cannot be read as it was") {
		val claiming = stamped(signed).withClaimedLength(more = 1_000_000)
		val document = withData(stamped(claiming), lists)
		var reads = 0
		val factory = TimestampHidingPdfObjectFactory(
			reading { if (reads++ == 1) throw DSSException("The document is not accessible") },
		)

		seen(document, factory).told() shouldBe listOf("2 lists", "timestamp", "2 lists", "signature")
		reads shouldBe 2
	}

	/** What [TimestampHidingPdfObjectFactory.readyToExtend] makes of [document]. */
	fun ready(document: ByteArray): ByteArray =
		TimestampHidingPdfObjectFactory(plain).also { seen(document, it) }.readyToExtend(document)

	mapOf(
		"a space" to " ", "a tab" to "\t", "a carriage return" to "\r", "a line feed" to "\n", "a line break" to "\r\n",
	).forEach { (name, next) ->
		test("a timestamp made for the document and $name does not verify once the document is extended") {
			val document = lab.withEarlyTimestamp(signed, server, next)
			val foreseen = document + next.encodeToByteArray()
			seen(foreseen, TimestampHidingPdfObjectFactory(plain)).told() shouldBe listOf("timestamp", "signature")

			repeat(20) {
				val extended = ready(document) + next.encodeToByteArray()

				extended.copyOf(document.size) shouldBe document
				extended.drop(document.size).forAll { it.toInt().toChar() shouldBeIn " \t\r\n".toList() }
				seen(extended, TimestampHidingPdfObjectFactory(plain)).told() shouldBe listOf("signature")
			}
		}
	}

	test("nobody can foresee what comes after a document with a timestamp that does not verify") {
		val document = lab.brokenTimestamps(server).values.first()(signed)

		List(10) { ready(document).toHexString() }.toSet() shouldHaveSize 10
	}

	test("a document whose timestamps verify is extended as it is, also when they are hidden") {
		val document = stamped(signed)
		val hidden = seen(document, plain).timestampIds().toSet()

		listOf(signed to emptySet(), document to emptySet(), document to hidden).forEach { (read, hides) ->
			val factory = TimestampHidingPdfObjectFactory(plain, hides).also { seen(read, it) }

			factory.readyToExtend(read) shouldBeSameInstanceAs read
		}
	}
})
