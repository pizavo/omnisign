package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import cz.pizavo.omnisign.data.repository.DocumentWorkLimits
import cz.pizavo.omnisign.data.repository.WorkCheckingPdfReader
import cz.pizavo.omnisign.data.repository.WorkClock
import cz.pizavo.omnisign.data.repository.run
import eu.europa.esig.dss.model.CommonDocument
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pdf.PdfDssDict
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import org.apache.pdfbox.cos.COSName
import java.io.InputStream
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that an [UnpackingBudget] holds the objects of a document to their limit in every state DSS opens, and the
 * certificates and revocation data DSS copies from it, that it counts nothing twice that is kept once, and that the
 * names of a document do not stay in memory after it.
 */
class UnpackingBudgetTest : FunSpec({

	/** A budget of [objects] bytes for the objects of a document. */
	fun budget(objects: Long) = UnpackingBudget(UnpackingLimits(stream = 100_000, together = 100_000, objects))

	/** A document with [count] arrays, which take 80 bytes each. */
	fun document(count: Int) = InMemoryDocument(HandwrittenPdf(5 to "[" + "[]".repeat(count) + "]").plain())

	/** A piece of work that sees to nothing but that [clock] is read. */
	fun work(clock: WorkClock = WorkClock()) = DocumentWork(DocumentWorkLimits(10.seconds), clock)

	test("a document whose objects take too much is refused, and so is any other after it") {
		val budget = budget(objects = 50_000)

		budget.countObjects(document(100))
		budget.exceeded shouldBe false
		shouldThrow<ObjectsTooLargeException> { budget.countObjects(document(1_000)) }
		budget.exceeded shouldBe true
		shouldThrow<ObjectsTooLargeException> { budget.countObjects(document(100)) }
	}

	test("each state of a document may take all of the limit, and counts once however often it is opened") {
		val budget = budget(objects = 50_000)
		val clock = WorkClock()

		work(clock).run {
			(100..500 step 100).forEach { budget.countObjects(document(it)) }
			val reads = clock.reads
			reads shouldBeGreaterThan 0
			repeat(20) { budget.countObjects(document(500)) }
			clock.reads shouldBe reads
		}
		budget.exceeded shouldBe false
	}

	test("the objects that a document does not list are known however often it is opened") {
		val budget = budget(objects = 50_000)
		val document = InMemoryDocument(
			HandwrittenPdf(3 to "<</Type/Page/Parent 2 0 R/X 5 0 R>>", 5 to "<<>>").plain(unlisted = setOf(5)),
		)

		repeat(2) { budget.countObjects(document).found.map { it.number } shouldBe listOf(5L) }
		budget.countObjects(document(1)) shouldBe UnlistedObjects.NONE
	}

	test("a document that is not in memory counts too") {
		val pdf = document(1_000).bytes
		val stored = object : CommonDocument() {
			override fun openStream(): InputStream = pdf.inputStream()
		}

		shouldThrow<ObjectsTooLargeException> { budget(objects = 50_000).countObjects(stored) }
	}

	/**
	 * A document that names one stream of [size] bytes, a revocation list as it seems, for each of [signatures]. They
	 * have it in the entry [name] of what a document keeps for them, as the only one of an array if it [isListed].
	 */
	fun revocations(signatures: Int, size: Int, name: String = "CRL", isListed: Boolean = true): ByteArray {
		val each = if (isListed) "<</$name[6 0 R]>>" else "<</$name 6 0 R>>"
		val keys = List(signatures) { "/" + it.toString().padStart(40, '0') + each }
		return HandwrittenPdf(
			1 to "<</Type/Catalog/Pages 2 0 R/DSS<</VRI 5 0 R>>>>",
			5 to "<<${keys.joinToString("")}>>",
			6 to "<</Length $size>>stream\n${"0".repeat(size)}\nendstream",
		).plain()
	}

	/** What DSS reads of the certificates and the revocation data in [pdf]. */
	fun dictionaryOf(pdf: ByteArray): PdfDssDict? =
		WorkCheckingPdfReader(PdfBoxDocumentReader(InMemoryDocument(pdf)), work()).use { it.dssDictionary }

	test("revocation data that many signatures name counts for each of them") {
		val few = revocations(signatures = 10, size = 1_000)
		val many = revocations(signatures = 100, size = 1_000)

		budget(objects = 80_000).run {
			during { dictionaryOf(few) }.shouldNotBeNull().vrIs shouldHaveSize 10
			exceeded shouldBe false
		}
		budget(objects = 80_000).run {
			shouldThrow<ObjectsTooLargeException> { during { dictionaryOf(many) } }
			exceeded shouldBe true
		}
		dictionaryOf(many).shouldNotBeNull().vrIs shouldHaveSize 100
	}

	test("a revocation list counts for its size, a certificate or an OCSP answer for more, and a timestamp too") {
		mapOf("CRL" to 1, "OCSP" to 3, "Cert" to 3).forEach { (name, copies) ->
			withClue(name) {
				val pdf = revocations(signatures = 1, size = 10_000, name)

				budget(objects = 6_144L + copies * 10_000).run {
					during { runCatching { dictionaryOf(pdf) } }
					exceeded shouldBe false
				}
				budget(objects = 6_143L + copies * 10_000).run {
					during { runCatching { dictionaryOf(pdf) } }
					exceeded shouldBe true
				}
			}
		}
		budget(objects = 16_143).run {
			during { runCatching { dictionaryOf(revocations(1, 10_000, "TS", isListed = false)) } }
			exceeded shouldBe true
		}
	}

	test("copies for several states of a document count together, unless one state has the same as the last") {
		val budget = budget(objects = 100)

		repeat(3) { budget.countCopies { meter -> meter.add(60); "the same" } shouldBe "the same" }
		budget.countCopies { meter -> meter.add(90); null }.shouldBeNull()
		budget.countCopies { meter -> meter.add(40); "others" } shouldBe "others"
		budget.exceeded shouldBe false
		shouldThrow<ObjectsTooLargeException> { budget.countCopies { meter -> meter.add(1); "more" } }
		budget.exceeded shouldBe true
	}

	test("the copies for a state are given up as soon as they take more than is left") {
		val budget = budget(objects = 100)
		var isRead = false

		budget.countCopies { meter -> meter.add(60); "copies" }
		shouldThrow<ObjectsTooLargeException> { budget.countCopies { meter -> meter.add(101); isRead = true } }
		isRead shouldBe false
	}

	test("what DSS keeps besides counts together with the copies") {
		val budget = budget(objects = 100)

		budget.countCopies { meter -> meter.add(60); "copies" }
		budget.countKept(20)
		budget.countKept(20)
		budget.exceeded shouldBe false
		shouldThrow<ObjectsTooLargeException> { budget.countKept(1) }
		budget.exceeded shouldBe true
		shouldThrow<ObjectsTooLargeException> { budget.countKept(0) }
	}

	test("what is dropped with a state of the document may take all of the limit each time") {
		val budget = budget(objects = 100)

		repeat(3) { budget.countAlone { meter -> meter.add(100); it } shouldBe it }
		budget.countKept(100)
		budget.exceeded shouldBe false
		shouldThrow<ObjectsTooLargeException> { budget.countAlone { meter -> meter.add(101) } }
		budget.exceeded shouldBe true
	}

	test("a refusal that is swallowed on the way still refuses the document") {
		val budget = budget(objects = 100)

		shouldThrow<ObjectsTooLargeException> { budget.countCopies { meter -> runCatching { meter.add(101) } } }
		budget.exceeded shouldBe true
	}

	test("the names in a document do not stay in memory after it, except those PDFBox knows anyway") {
		var name: COSName? = null
		budget(objects = 0).during {
			name = COSName.getPDFName("OnlyInThisDocument")
			COSName.getPDFName("OnlyInThisDocument") shouldBeSameInstanceAs name
		}

		COSName.getPDFName("OnlyInThisDocument") shouldNotBeSameInstanceAs name
		COSName.getPDFName("OnlyInThisDocument") shouldBe name
		COSName.getPDFName("Pages") shouldBeSameInstanceAs COSName.PAGES
	}
})
