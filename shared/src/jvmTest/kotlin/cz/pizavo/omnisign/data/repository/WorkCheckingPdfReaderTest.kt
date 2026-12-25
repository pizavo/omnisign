package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PdfObjectKey
import eu.europa.esig.dss.pades.validation.PdfSignatureField
import eu.europa.esig.dss.pdf.AnnotationBox
import eu.europa.esig.dss.pdf.PdfAnnotation
import eu.europa.esig.dss.pdf.PdfArray
import eu.europa.esig.dss.pdf.PdfDict
import eu.europa.esig.dss.pdf.PdfDocumentReader
import eu.europa.esig.dss.pdf.PdfSigDictWrapper
import eu.europa.esig.dss.pdf.PdfSimpleObject
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bouncycastle.asn1.DERUTF8String
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that a [WorkCheckingPdfReader] checks its [DocumentWork] through every dictionary and array it hands
 * out, and that these hold what the reader below reads.
 */
class WorkCheckingPdfReaderTest : FunSpec({

	/** A piece of work with time left. */
	fun idle() = DocumentWork(DocumentWorkLimits(10.seconds), WorkClock())

	/** Whether [block] ends an operation whose time is used up, within the 256 calls between two looks at the clock. */
	fun endsWork(block: (DocumentWork) -> Unit): Boolean {
		val work = DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock())
		return runCatching { work.run { repeat(256) { block(work) } } }.exceptionOrNull() is DocumentTooCostlyError
	}

	val inner = mockk<PdfDict>()
	val key = mockk<PdfObjectKey>()
	val value = mockk<PdfSimpleObject>()
	val array = mockk<PdfArray> {
		every { size() } returns 2
		every { getObject(0) } returns inner
		every { getObject(1) } returns value
		every { getAsDict(0) } returns inner
		every { getAsDict(1) } returns null
		every { getObjectKey(0) } returns key
		every { this@mockk.toString() } returns "[array]"
	}
	val stream = ByteArrayInputStream(byteArrayOf(1))
	val dict = mockk<PdfDict> {
		every { list() } returns arrayOf("Dict", "Array", "Value")
		every { getObject("Dict") } returns inner
		every { getObject("Array") } returns array
		every { getObject("Value") } returns value
		every { getObject("None") } returns null
		every { getAsDict("Dict") } returns inner
		every { getAsDict("None") } returns null
		every { getAsArray("Array") } returns array
		every { getAsArray("None") } returns null
		every { getObjectKey("Dict") } returns key
		every { getStringValue("Name") } returns "text"
		every { rawStreamSize } returns 1L
		every { createRawInputStream() } returns stream
		every { this@mockk.toString() } returns "<<dict>>"
	}

	test("a dictionary holds what the one below holds, its dictionaries and arrays wrapped as well") {
		val checked = WorkCheckingPdfDict(dict, idle())

		checked.list().toList() shouldContainExactly listOf("Dict", "Array", "Value")
		checked.getObject("Dict").shouldBeInstanceOf<WorkCheckingPdfDict>()
		checked.getObject("Array").shouldBeInstanceOf<WorkCheckingPdfArray>()
		checked.getObject("Value") shouldBeSameInstanceAs value
		checked.getObject("None").shouldBeNull()
		checked.getAsDict("Dict").shouldBeInstanceOf<WorkCheckingPdfDict>()
		checked.getAsDict("None").shouldBeNull()
		checked.getAsArray("Array").shouldBeInstanceOf<WorkCheckingPdfArray>()
		checked.getAsArray("None").shouldBeNull()
		checked.getObjectKey("Dict") shouldBeSameInstanceAs key
		checked.getStringValue("Name") shouldBe "text"
		checked.rawStreamSize shouldBe 1L
		checked.createRawInputStream() shouldBeSameInstanceAs stream
		checked.toString() shouldBe "<<dict>>"
	}

	test("an array holds what the one below holds, its dictionaries wrapped as well") {
		val checked = WorkCheckingPdfArray(array, idle())

		checked.size() shouldBe 2
		checked.getObject(0).shouldBeInstanceOf<WorkCheckingPdfDict>()
		checked.getObject(1) shouldBeSameInstanceAs value
		checked.getAsDict(0).shouldBeInstanceOf<WorkCheckingPdfDict>()
		checked.getAsDict(1).shouldBeNull()
		checked.getObjectKey(0) shouldBeSameInstanceAs key
		checked.toString() shouldBe "[array]"
	}

	test("reading a dictionary or an array ends the operation whose time is used up") {
		mapOf<String, (DocumentWork) -> Unit>(
			"the names of a dictionary" to { WorkCheckingPdfDict(dict, it).list() },
			"an object of a dictionary" to { WorkCheckingPdfDict(dict, it).getObject("Value") },
			"a dictionary of a dictionary" to { WorkCheckingPdfDict(dict, it).getAsDict("Dict") },
			"an array of a dictionary" to { WorkCheckingPdfDict(dict, it).getAsArray("Array") },
			"a key of a dictionary" to { WorkCheckingPdfDict(dict, it).getObjectKey("Dict") },
			"the size of a stream" to { WorkCheckingPdfDict(dict, it).rawStreamSize },
			"the bytes of a stream" to { WorkCheckingPdfDict(dict, it).createRawInputStream() },
			"an object of an array" to { WorkCheckingPdfArray(array, it).getObject(1) },
			"a dictionary of an array" to { WorkCheckingPdfArray(array, it).getAsDict(0) },
			"a key of an array" to { WorkCheckingPdfArray(array, it).getObjectKey(0) },
			"an object of a wrapped dictionary" to {
				every { inner.getObject("Value") } returns value
				(WorkCheckingPdfDict(dict, it).getObject("Dict") as PdfDict).getObject("Value")
			},
		).forEach { (name, read) -> withClue(name) { endsWork(read) shouldBe true } }
	}

	test("the bytes and the size of a stream are checked at once, since DSS reads it whole") {
		listOf<(PdfDict) -> Unit>({ it.rawStreamSize }, { it.createRawInputStream() }).forEach { read ->
			val work = DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock())
			shouldThrow<DocumentTooCostlyError> { work.run { read(WorkCheckingPdfDict(dict, work)) } }
		}
	}

	test("the object in a stream is refused when working with it takes too long, and handed out otherwise") {
		val name = DERUTF8String("a" + "\u0301".repeat(1_000)).encoded
		val streams = mockk<PdfArray> {
			every { getStreamBytes(0) } returns name
			every { getStreamBytes(1) } returns null
		}
		val streamed = mockk<PdfDict> { every { streamBytes } returns name }
		val empty = mockk<PdfDict> { every { streamBytes } returns null }

		listOf<(DocumentWork) -> ByteArray?>(
			{ WorkCheckingPdfArray(streams, it).getStreamBytes(0) },
			{ WorkCheckingPdfDict(streamed, it).streamBytes },
		).forEach { read ->
			/** Read the object with [left] before the time is used up. */
			fun read(left: Duration) = DocumentWork(DocumentWorkLimits(left), WorkClock()).let { it.run { read(it) } }

			read(left = 11.milliseconds) shouldBeSameInstanceAs name
			shouldThrow<DocumentTooCostlyError> { read(left = 10.milliseconds) }
		}
		WorkCheckingPdfArray(streams, idle()).getStreamBytes(1).shouldBeNull()
		WorkCheckingPdfDict(empty, idle()).streamBytes.shouldBeNull()
	}

	test("the content of a signature is refused when working with it takes too long") {
		val signature = mockk<PdfSigDictWrapper>(relaxed = true) {
			every { contents } returns DERUTF8String("a" + "\u0301".repeat(1_000)).encoded
		}
		val reader = mockk<PdfDocumentReader> { every { extractSigDictionaries() } returns listOf(signature) }

		/** Ask for the signatures with [left] before the time is used up. */
		fun signatures(left: Duration) = DocumentWork(DocumentWorkLimits(left), WorkClock())
			.let { it.run { WorkCheckingPdfReader(reader, it).extractSigDictionaries() } }

		signatures(left = 11.milliseconds) shouldContainExactly listOf(signature)
		shouldThrow<DocumentTooCostlyError> { signatures(left = 10.milliseconds) }
	}

	test("the revocation material of the document is read through the wrapped catalog") {
		val certificate = CostlyDocuments().certificateNamed("a" + "\u0301".repeat(1_000))
		val material = mockk<PdfDict>(relaxed = true) {
			every { getAsArray(any()) } returns null
			every { getAsDict(any()) } returns null
			every { getAsArray("Certs") } returns mockk<PdfArray>(relaxed = true) {
				every { size() } returns 1
				every { getStreamBytes(0) } returns certificate
			}
		}
		val catalog = mockk<PdfDict>(relaxed = true) { every { getAsDict("DSS") } returns material }
		val reader = mockk<PdfDocumentReader> { every { catalogDictionary } returns catalog }

		/** Read the material with [left] before the time is used up. */
		fun material(left: Duration) = DocumentWork(DocumentWorkLimits(left), WorkClock())
			.let { it.run { WorkCheckingPdfReader(reader, it).dssDictionary } }

		material(left = 1.seconds).shouldNotBeNull().getCERTs().values.single().encoded shouldBe certificate
		shouldThrow<DocumentTooCostlyError> { material(left = 10.milliseconds) }
		every { catalog.getAsDict("DSS") } returns null
		material(left = 1.seconds).shouldBeNull()
	}

	test("a dictionary with so many names that comparing them takes too long is refused with the names") {
		/** Ask a dictionary of [count] names of [length] characters for them, with ten milliseconds left. */
		fun names(count: Int, length: Int) {
			val large = mockk<PdfDict> { every { list() } returns Array(count) { "N".repeat(length) } }
			val work = DocumentWork(DocumentWorkLimits(10_000_000.nanoseconds), WorkClock())
			work.run { WorkCheckingPdfDict(large, work).list().size shouldBe count }
		}

		names(count = 2_000, length = 1)
		shouldThrow<DocumentTooCostlyError> { names(count = 2_300, length = 1) }
		shouldThrow<DocumentTooCostlyError> { names(count = 1_000, length = 100) }
	}

	test("the catalog and the fields of the signatures are wrapped, the latter once") {
		val field = mockk<PdfDict>(relaxed = true) { every { getAsDict(any()) } returns null }
		val signature = mockk<PdfSigDictWrapper>(relaxed = true) {
			every { signatureFields } returns listOf(PdfSignatureField(field))
		}
		val fields = mutableListOf<List<PdfSignatureField>>()
		every { signature.setSignatureFields(capture(fields)) } returns Unit
		val reader = mockk<PdfDocumentReader> {
			every { catalogDictionary } returns dict
			every { extractSigDictionaries() } returns listOf(signature)
			every { numberOfPages } returns 7
		}
		val checked = WorkCheckingPdfReader(reader, idle())

		checked.catalogDictionary.shouldBeInstanceOf<WorkCheckingPdfDict>().list().size shouldBe 3
		repeat(2) { checked.extractSigDictionaries() shouldContainExactly listOf(signature) }
		checked.numberOfPages shouldBe 7

		verify(exactly = 1) { reader.extractSigDictionaries() }
		fields.single().single().dictionary.shouldBeInstanceOf<WorkCheckingPdfDict>()
	}

	test("the annotations of a page end the operation when comparing them would take too long") {
		/** Ask for [count] annotations with names of [length] characters, [left] before the time is used up. */
		fun annotations(count: Int, length: Int, left: Duration) {
			val all = List(count) {
				PdfAnnotation(AnnotationBox(0f, 0f, 1f, 1f)).apply { if (length > 0) name = "N".repeat(length) }
			}
			val reader = mockk<PdfDocumentReader> { every { getPdfAnnotations(3) } returns all }
			val work = DocumentWork(DocumentWorkLimits(left), WorkClock())
			work.run { WorkCheckingPdfReader(reader, work).getPdfAnnotations(3) shouldBeSameInstanceAs all }
		}

		annotations(count = 999, length = 0, left = 10_000_000.nanoseconds)
		shouldThrow<DocumentTooCostlyError> { annotations(count = 1_000, length = 0, left = 10_000_000.nanoseconds) }
		shouldThrow<DocumentTooCostlyError> { annotations(count = 100, length = 1_000, left = 1_000_000.nanoseconds) }
		shouldThrow<DocumentTooCostlyError> { annotations(count = 0, length = 0, left = Duration.ZERO) }
	}

	test("a state of the document is not opened when the time is used up already") {
		val damaged = InMemoryDocument("%PDF-1.7\ndamaged\n%%EOF\n".toByteArray())
		val service = WorkCheckingPdfObjectFactory().newPAdESSignatureService()

		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run { service.getRevisions(damaged, null) }
		}
		shouldThrow<Exception> { idle().run { service.getRevisions(damaged, null) } }
	}

	test("annotations that cannot be read are a reason for DSS to go on with the next page, whatever the reason is") {
		listOf(IllegalStateException("damaged"), ClassCastException(), IOException("damaged")).forEach { reason ->
			val reader = mockk<PdfDocumentReader> { every { getPdfAnnotations(1) } throws reason }
			val work = idle()

			shouldThrow<IOException> { work.run { WorkCheckingPdfReader(reader, work).getPdfAnnotations(1) } }
		}
	}

	test("a page is not read when the time is used up already") {
		val reader = mockk<PdfDocumentReader>()
		val work = DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock())

		shouldThrow<DocumentTooCostlyError> { work.run { WorkCheckingPdfReader(reader, work).getPdfAnnotations(1) } }

		verify(exactly = 0) { reader.getPdfAnnotations(any()) }
	}
})
