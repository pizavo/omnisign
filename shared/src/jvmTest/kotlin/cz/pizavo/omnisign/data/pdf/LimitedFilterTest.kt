package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSingleElement
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.cos.COSStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Verifies what [LimitedFilter] and [UnpackingBudget] make of the streams PDFBox unpacks, with limits of a few
 * kilobytes: a stream within them comes out whole, one that goes over is given up on, whether by itself or because of
 * the others, and so is one that says it is too large before a filter reserves memory for it. No picture is unpacked.
 */
class LimitedFilterTest : FunSpec({

	/** A budget of [stream] bytes for one stream and [together] for all. */
	fun budget(stream: Long, together: Long = 100 * stream) =
		UnpackingBudget(UnpackingLimits(stream, together, objects = 0))

	/** Parameters of a filter with these [entries]. */
	fun parameters(vararg entries: Pair<COSName, Long>) = COSDictionary().apply {
		entries.forEach { (name, value) -> setLong(name, value) }
	}

	/** A stream of [data] packed with [filter], known in its document by [number], with the filter's [parameters]. */
	fun stream(
		data: ByteArray,
		filter: COSBase = COSName.FLATE_DECODE,
		number: Long = 1,
		parameters: COSDictionary? = null,
	) = COSStream().apply {
		key = COSObjectKey(number, 0)
		createOutputStream(filter).use { it.write(data) }
		parameters?.let { setItem(COSName.DECODE_PARMS, it) }
	}

	/** Unpack [this] stream. */
	fun COSStream.unpack(): ByteArray = createInputStream().use { it.readBytes() }

	val filters = listOf(
		COSName.FLATE_DECODE, COSName.LZW_DECODE, COSName.RUN_LENGTH_DECODE, COSName.ASCII_HEX_DECODE,
		COSName.ASCII85_DECODE,
	)
	val pictureFilters = listOf("CCITTFaxDecode", "CCF", "DCTDecode", "DCT", "JPXDecode", "JBIG2Decode")

	test("a stream within the limit unpacks to what was packed, with any filter") {
		val data = ByteArray(4_000) { (it % 7).toByte() }

		filters.forEach { filter ->
			val budget = budget(stream = 4_000)

			budget.during { stream(data, filter).unpack() } shouldBe data
			budget.exceeded shouldBe false
		}
	}

	test("a stream that goes over the limit is given up on, with any filter, and the budget tells of it") {
		filters.forEach { filter ->
			val budget = budget(stream = 3_999)

			shouldThrow<StreamTooLargeException> { budget.during { stream(ByteArray(4_000), filter).unpack() } }
			budget.exceeded shouldBe true
		}
	}

	test("a stream packed twice is held to the limit at each step") {
		val twice = COSArray(listOf(COSName.ASCII85_DECODE, COSName.FLATE_DECODE))

		shouldThrow<StreamTooLargeException> {
			budget(stream = 3_999).during { stream(ByteArray(4_000), twice).unpack() }
		}
		budget(stream = 4_000).during { stream(ByteArray(4_000), twice).unpack() } shouldBe ByteArray(4_000)
	}

	test("streams are held to a limit together, where each of them alone would pass") {
		val budget = budget(stream = 4_000, together = 10_000)

		budget.during {
			repeat(2) { stream(ByteArray(4_000), number = it.toLong()).unpack() }
			budget.exceeded shouldBe false
			shouldThrow<StreamTooLargeException> { stream(ByteArray(4_000), number = 2).unpack() }
		}
		budget.exceeded shouldBe true
	}

	test("streams may take all of their limit together, and not a byte more") {
		val exact = budget(stream = 4_000, together = 8_000)
		val short = budget(stream = 4_000, together = 7_999)

		listOf(exact, short).forEach { budget ->
			budget.during { runCatching { repeat(2) { stream(ByteArray(4_000), number = it.toLong()).unpack() } } }
		}

		exact.exceeded shouldBe false
		short.exceeded shouldBe true
	}

	test("streams that differ in their data count each, even if they have the same number") {
		listOf(COSName.FLATE_DECODE, COSName.RUN_LENGTH_DECODE).forEach { filter ->
			budget(stream = 4_000, together = 4_000).during {
				stream(ByteArray(4_000), filter).unpack()
				shouldThrow<StreamTooLargeException> { stream(ByteArray(4_000) { 1 }, filter).unpack() }
			}
		}
	}

	test("a stream that is read again does not count again") {
		val budget = budget(stream = 4_000, together = 4_000)
		val stream = stream(ByteArray(4_000))

		budget.during { repeat(5) { stream.unpack() } }

		budget.exceeded shouldBe false
	}

	test("nothing is limited outside a budget, nor after one") {
		val stream = stream(ByteArray(4_000))
		shouldThrow<StreamTooLargeException> { budget(stream = 1).during { stream.unpack() } }

		stream.unpack() shouldBe ByteArray(4_000)
	}

	test("a budget holds on every thread its operation goes on, and nowhere else") {
		val stream = stream(ByteArray(4_000))
		val budget = budget(stream = 1)

		budget.during {
			withContext(Dispatchers.IO) { shouldThrow<StreamTooLargeException> { stream.unpack() } }
			var elsewhere: ByteArray? = null
			thread { elsewhere = stream.unpack() }.join()
			elsewhere shouldBe ByteArray(4_000)
		}

		budget.exceeded shouldBe true
	}

	test("a row that a predictor would need is refused before it is reserved") {
		val huge = parameters(COSName.PREDICTOR to 12, COSName.COLUMNS to 5_000)
		val fits = parameters(COSName.PREDICTOR to 12, COSName.COLUMNS to 4_000)
		val wide = parameters(
			COSName.PREDICTOR to 2, COSName.COLUMNS to 1_000, COSName.COLORS to 4, COSName.BITS_PER_COMPONENT to 16,
		)
		val absurd = parameters(
			COSName.PREDICTOR to 2, COSName.COLUMNS to Int.MAX_VALUE.toLong(), COSName.COLORS to 32,
			COSName.BITS_PER_COMPONENT to Int.MAX_VALUE.toLong(),
		)
		val unused = parameters(COSName.PREDICTOR to 1, COSName.COLUMNS to 5_000)
		val budget = budget(stream = 4_000, together = 4_000)

		budget.during {
			listOf(fits, unused).forEach { stream(ByteArray(0), parameters = it).unpack() shouldBe ByteArray(0) }
			budget.exceeded shouldBe false
			listOf(huge, wide, absurd).forEach {
				shouldThrow<StreamTooLargeException> { stream(ByteArray(0), parameters = it).unpack() }
			}
		}
	}

	test("a predictor whose rows have no samples ends in an error instead of never") {
		val stream = stream(
			ByteArray(10), parameters = parameters(COSName.PREDICTOR to 2, COSName.COLUMNS to 0),
		)
		val outcomes = CopyOnWriteArrayList<Result<ByteArray>>()

		val reader = thread(isDaemon = true) {
			outcomes += runCatching { runBlocking { budget(stream = 4_000).during { stream.unpack() } } }
		}
		reader.join(5_000)

		outcomes.map { it.exceptionOrNull() is IOException } shouldHaveSingleElement true
	}

	/** A stream of a few bytes that names [filters], as [adjust] completes it. */
	fun packedAs(vararg filters: String, adjust: COSStream.() -> Unit = {}) = COSStream().apply {
		createRawOutputStream().use { it.write(ByteArray(10)) }
		setItem(COSName.FILTER, COSArray(filters.map(COSName::getPDFName)))
		adjust()
	}

	test("a stream that is packed like a picture and is none is refused, before it is unpacked") {
		pictureFilters.forEach { filter ->
			withClue(filter) {
				val budget = budget(stream = 4_000)

				budget.during { shouldThrow<StreamTooLargeException> { packedAs(filter).unpack() } }
				budget.exceeded shouldBe true
			}
		}
	}

	test("a picture is never unpacked, however it is packed, but is seen to have something in it") {
		val picture = stream(ByteArray(4_000)).apply { setItem(COSName.SUBTYPE, COSName.IMAGE) }
		val pictures = pictureFilters.map { filter ->
			packedAs("FlateDecode", filter) { setItem(COSName.SUBTYPE, COSName.IMAGE) }
		}
		val budget = budget(stream = 10)

		(pictures + picture).forEach { budget.during { it.unpack() } shouldBe ByteArray(1) }

		budget.exceeded shouldBe false
		picture.unpack() shouldBe ByteArray(4_000)
	}

	test("a stream that can hold objects or the cross-reference table is no picture, even if it says so") {
		listOf(COSName.FIRST, COSName.W).forEach { entry ->
			val stream = stream(ByteArray(4_000)).apply {
				setItem(COSName.SUBTYPE, COSName.IMAGE)
				setItem(entry, COSInteger.ONE)
			}

			budget(stream = 4_000).during { stream.unpack() } shouldBe ByteArray(4_000)
			budget(stream = 3_999).during { shouldThrow<StreamTooLargeException> { stream.unpack() } }
		}
	}

	test("a stream that is refused is unreadable to PDFBox, like a damaged one") {
		shouldThrow<IOException> { budget(stream = 1).during { stream(ByteArray(4_000)).unpack() } }
			.shouldBeInstanceOf<StreamTooLargeException>()
	}
})
