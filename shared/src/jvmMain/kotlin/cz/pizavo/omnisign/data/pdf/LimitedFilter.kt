package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.filter.DecodeOptions
import org.apache.pdfbox.filter.DecodeResult
import org.apache.pdfbox.filter.Filter
import org.apache.pdfbox.filter.FilterFactory
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.IdentityHashMap

/**
 * One of PDFBox's filters, which unpack the streams of a PDF, held to the [UnpackingBudget] in force.
 *
 * PDFBox has no limit of its own on what a stream unpacks to and offers no way to add one, but it looks every filter
 * up in one table, so [install] puts a [LimitedFilter] in front of each filter there. This covers the streams PDFBox
 * unpacks by itself while it opens a file, those that hold objects or the cross-reference table, as much as those that
 * DSS asks for. Without a budget in force, a filter works as it always did.
 *
 * The data that comes out is counted as it is written. A predictor makes a filter reserve memory before that, as much
 * as the document tells it to, so the size the document states is checked before the filter is started.
 *
 * Within a budget, no picture is unpacked, as nothing that is done with a document there needs its pixels. DSS does ask
 * for a picture in the look of a field that was changed after signing, only to see whether it is empty, and gets
 * [PIXELS]. A stream that is packed like a picture and does not call itself one is refused: it can only be there to
 * take up memory, since objects, certificates and revocation data are never packed that way.
 */
internal class LimitedFilter private constructor(private val filter: Filter, private val name: COSName) : Filter() {

	override fun decode(
		encoded: InputStream,
		decoded: OutputStream,
		parameters: COSDictionary,
		index: Int,
	): DecodeResult = decode(encoded, decoded, parameters, index, DecodeOptions.DEFAULT)

	override fun decode(
		encoded: InputStream,
		decoded: OutputStream,
		parameters: COSDictionary,
		index: Int,
		options: DecodeOptions,
	): DecodeResult {
		val budget = UnpackingBudget.current ?: return filter.decode(encoded, decoded, parameters, index, options)
		if (parameters.isPicture()) {
			decoded.write(PIXELS)
			return DecodeResult.createDefault()
		}
		if (name in PICTURE_FILTERS) budget.refuse()
		budget.check(rowSize(getDecodeParams(parameters, index)))
		val input = DigestInputStream(encoded, MessageDigest.getInstance("SHA-256"))
		val output = MeasuredOutput(decoded, budget)
		val result = filter.decode(input, output, parameters, index, options)
		budget.count("${parameters.key} ${input.messageDigest.digest().toHexString()}", output.size)
		return result
	}

	override fun encode(input: InputStream, encoded: OutputStream, parameters: COSDictionary) =
		filter.encode(input, encoded, parameters, 0)

	/**
	 * Whether this is the dictionary of a picture. One with an entry that a stream needs to hold objects or the
	 * cross-reference table is none, whatever it says, so that nothing in a document goes unnoticed that way.
	 */
	private fun COSDictionary.isPicture() = getCOSName(COSName.SUBTYPE) == COSName.IMAGE &&
		!containsKey(COSName.FIRST) && !containsKey(COSName.W)

	/**
	 * The bytes of one row of samples, which this filter reserves when its [parameters] name a predictor.
	 *
	 * @throws IOException When a row has no samples, as PDFBox would never get to the end of such a stream.
	 */
	private fun rowSize(parameters: COSDictionary): Long {
		if (parameters.getInt(COSName.PREDICTOR) <= 1) return 0
		val bits = parameters.getInt(COSName.COLUMNS, 1).toDouble() *
			minOf(parameters.getInt(COSName.COLORS, 1), MAX_COLORS) *
			parameters.getInt(COSName.BITS_PER_COMPONENT, Byte.SIZE_BITS)
		if (bits <= 0) throw IOException("The rows of a stream have no samples")
		return (bits / Byte.SIZE_BITS).toLong()
	}

	/** Passes what is written on to [target], as long as [budget] allows it. */
	private class MeasuredOutput(
		private val target: OutputStream,
		private val budget: UnpackingBudget,
	) : FilterOutputStream(target) {

		/** The bytes written so far. */
		var size = 0L
			private set

		override fun write(byte: Int) {
			grow(1)
			target.write(byte)
		}

		override fun write(buffer: ByteArray, offset: Int, length: Int) {
			grow(length)
			target.write(buffer, offset, length)
		}

		/** Make room for [count] more bytes, unless the budget has none. */
		private fun grow(count: Int) {
			size += count
			budget.check(size)
		}
	}

	companion object {
		private const val MAX_COLORS = 32

		/** The byte that stands for the pixels of a picture, which is enough to tell that it has some. */
		private const val PIXELS = 0

		private val PICTURE_FILTERS = setOf(
			COSName.CCITTFAX_DECODE, COSName.CCITTFAX_DECODE_ABBREVIATION, COSName.DCT_DECODE,
			COSName.DCT_DECODE_ABBREVIATION, COSName.JPX_DECODE, COSName.JBIG2_DECODE,
		)

		/** Puts the filters in place on its first use, and only then. */
		private val installed by lazy {
			val table = FilterFactory::class.java.getDeclaredField("filters").apply { isAccessible = true }

			@Suppress("UNCHECKED_CAST")
			val filters = table.get(FilterFactory.INSTANCE) as MutableMap<COSName, Filter>
			val limited = IdentityHashMap<Filter, LimitedFilter>()
			filters.replaceAll { name, filter -> limited.getOrPut(filter) { LimitedFilter(filter, name) } }
		}

		/** Put a [LimitedFilter] in front of each of PDFBox's filters, once for the whole program. */
		fun install() = installed
	}
}
