package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName

/**
 * One of the cross-references that PDFBox goes by when it reads a PDF. Each stands at the end of a state of the
 * document, and says where the objects are that this state has changed, or that they are gone.
 *
 * @property place Where it begins in the file.
 * @property isWhole Whether it leads to no older one and tells of every number, as the only one of a document does.
 *   Nothing that stands before such a one in the file is a part of the document but what it lists.
 * @param numbers The numbers it tells of, in ranges that are in order and do not touch.
 */
internal class CrossReference private constructor(
	val place: Int,
	val isWhole: Boolean,
	private val numbers: List<LongRange>,
) {

	/** Whether this says where the object with [number] is, or that there is none. */
	fun tellsOf(number: Long): Boolean = isWhole || numbers.binarySearch {
		when {
			it.last < number -> -1
			it.first > number -> 1
			else -> 0
		}
	} >= 0

	companion object {
		/** What the entries of a table end with: that of an object, and that of a number without one. */
		private const val ENTRY_KINDS = "nf"

		/** What a range takes while it is read, which need not have a single entry to it. */
		private const val RANGE = 60L

		/**
		 * The cross-reference at [place] in [text], a table with the [trailer] or a stream with that dictionary.
		 * Its ranges count towards the memory that [meter] allows.
		 */
		fun of(text: PdfText, place: Int, trailer: COSDictionary, meter: ObjectMeter): CrossReference {
			val begin = text.skipBlanks(place)
			val numbers = joined(
				if (text.hasTable(begin)) numbersInTable(text, begin, meter) else numbersInStream(trailer, meter),
			)
			val first = numbers.firstOrNull()
			return CrossReference(
				place = begin,
				isWhole = trailer.getLong(COSName.PREV) <= 0 && first != null && first.first == 0L &&
					first.last >= trailer.getLong(COSName.SIZE, Long.MAX_VALUE) - 1,
				numbers = numbers,
			)
		}

		/** The numbers that the table at [begin] in [text] has an entry for, however many it says there are. */
		private fun numbersInTable(text: PdfText, begin: Int, meter: ObjectMeter): List<LongRange> {
			val ranges = mutableListOf<LongRange>()
			var place = begin + PdfText.TABLE.length
			var first = 0L
			var next = 0L
			while (true) {
				val one = text.skipBlanks(place)
				val other = text.skipBlanks(text.skipDigits(one))
				val number = text.numberAt(one)
				if (number == null || text.numberAt(other) == null) break
				val end = text.skipDigits(other)
				val kind = text.skipBlanks(end)
				if (text[kind] in ENTRY_KINDS) {
					next++
					place = kind + 1
				} else {
					meter.add(RANGE)
					ranges += first until next
					first = number
					next = number
					place = end
				}
			}
			ranges += first until next
			return ranges
		}

		/** The numbers that the stream with [dictionary] has an entry for. */
		private fun numbersInStream(dictionary: COSDictionary, meter: ObjectMeter): List<LongRange> {
			val index = dictionary.getCOSArray(COSName.INDEX)
				?: return listOf(0L until dictionary.getLong(COSName.SIZE))
			return (0 until index.size() - 1 step 2).map { place ->
				meter.add(RANGE)
				val first = index.getInt(place).toLong()
				first until first + index.getInt(place + 1)
			}
		}

		/** These [ranges] in order, without empty ones, and with those joined that touch. */
		private fun joined(ranges: List<LongRange>): List<LongRange> {
			val apart = mutableListOf<LongRange>()
			ranges.filterNot { it.isEmpty() }.sortedBy { it.first }.forEach { range ->
				val last = apart.lastOrNull()
				if (last != null && range.first <= last.last + 1) {
					apart[apart.lastIndex] = last.first..maxOf(last.last, range.last)
				} else {
					apart += range
				}
			}
			return apart
		}
	}
}
