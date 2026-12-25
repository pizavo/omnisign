package cz.pizavo.omnisign.data.pdf

import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream

/**
 * Writes PDFs of one page from the texts of their [objects], by number, as no program would write them: with objects
 * inside others, with a table that lacks some or lists some that are not there, or with everything packed into one
 * stream. An object given for 1, 2 or 3 takes the place of the catalog, the list of pages or the page.
 */
class HandwrittenPdf(vararg objects: Pair<Int, String>) {

	private val objects = sortedMapOf(
		1 to "<</Type/Catalog/Pages 2 0 R>>",
		2 to "<</Type/Pages/Kids[3 0 R]/Count 1>>",
		3 to "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]>>",
		*objects,
	)

	/**
	 * The document with each object on its own, and a table of all of them but the [unlisted] ones. The text of an
	 * object may have others in it, each beginning with its number as usual.
	 */
	fun plain(unlisted: Set<Int> = emptySet()): ByteArray {
		val body = HEADER + objects.entries.joinToString("") { (number, text) -> "$number 0 obj\n$text\nendobj\n" }
		return (body + table(placesIn(body) - unlisted, start = body.length)).encodeToByteArray()
	}

	/**
	 * The document with all objects in one stream, those that are [apart] in a second one, packed like the table. The
	 * table names more in the first one, which are [lacking] there. The first number of [renamed], if any, is that of
	 * an object that its stream gives the second number. The table does not name that object.
	 */
	fun packed(
		apart: Set<Int> = emptySet(),
		lacking: Set<Int> = emptySet(),
		renamed: Pair<Int, Int>? = null,
	): ByteArray {
		val out = ByteArrayOutputStream().apply { write(HEADER.encodeToByteArray()) }
		val holders = objects.entries.partition { it.key !in apart }.toList().filter { it.isNotEmpty() }
		val rows = holders.flatMapIndexed { index, held ->
			val holder = objects.lastKey() + 1 + index
			val start = out.size()
			val texts = held.map { "${it.value}\n" }
			val places = held.zip(texts.runningFold(0) { place, text -> place + text.length })
				.joinToString("") { (each, place) ->
					"${if (each.key == renamed?.first) renamed.second else each.key} $place "
				}
			out.writeStream(
				holder, "/Type/ObjStm/N ${held.size}/First ${places.length}", places + texts.joinToString(""),
			)
			val absent = if (index == 0) lacking.map { it to listOf(2, holder, held.size) } else emptyList()
			held.mapIndexed { place, each -> each.key to listOf(2, holder, place) }
				.filter { it.first != renamed?.first } + absent + (holder to listOf(1, start, 0))
		}
		val number = objects.lastKey() + 1 + holders.size
		val start = out.size()
		val table = (rows + (number to listOf(1, start, 0))).joinToString("") { (_, row) ->
			row.joinToString("") { value -> List(3) { (value shr (8 * (2 - it)) and 0xff).toChar() }.joinToString("") }
		}
		out.writeStream(
			number,
			"/Type/XRef/Size ${number + 1}/Root 1 0 R/W[3 3 3]" +
				"/Index[${rows.joinToString(" ") { "${it.first} 1" }} $number 1]",
			table,
		)
		out.write("startxref\n$start\n%%EOF\n".encodeToByteArray())
		return out.toByteArray()
	}

	/** The document with a second table that has [count] entries of no bytes, for objects that are not there. */
	fun withEntries(count: Int): ByteArray {
		val document = plain()
		val first = document.decodeToString().substringAfterLast("startxref\n").substringBefore("\n")
		val out = ByteArrayOutputStream().apply { write(document) }
		out.writeStream(
			objects.lastKey() + 1,
			"/Type/XRef/Size ${1000 + count}/Root 1 0 R/W[0 0 0]/Index[1000 $count]/Prev $first", data = " ",
		)
		out.write("startxref\n${document.size}\n%%EOF\n".encodeToByteArray())
		return out.toByteArray()
	}

	companion object {
		private const val HEADER = "%PDF-1.7\n"

		/** Where each object in [text] is, by number. The last one with a number counts. */
		private fun placesIn(text: String): Map<Int, Int> =
			Regex("""(\d+) 0 obj""").findAll(text).associate { it.groupValues[1].toInt() to it.range.first }

		/** The table of [places], which stands at [start], and all that follows it. */
		private fun table(places: Map<Int, Int>, start: Int): String =
			"xref\n0 1\n0000000000 65535 f \n" + places.toSortedMap().entries.joinToString("") { (number, place) ->
				"$number 1\n${place.toString().padStart(10, '0')} 00000 n \n"
			} + "trailer\n<</Size ${places.keys.max() + 1}/Root 1 0 R>>\nstartxref\n$start\n%%EOF\n"

		/** Write a stream with [number], [entries] and [data], a byte for each character. */
		private fun ByteArrayOutputStream.writeStream(number: Int, entries: String, data: String) {
			val packed = ByteArrayOutputStream().also { packed ->
				DeflaterOutputStream(packed).use { it.write(data.toByteArray(Charsets.ISO_8859_1)) }
			}.toByteArray()
			write("$number 0 obj\n<<$entries/Filter/FlateDecode/Length ${packed.size}>>stream\n".encodeToByteArray())
			write(packed)
			write("\nendstream\nendobj\n".encodeToByteArray())
		}

		/** The text of [count] arrays, one in the other and each an object, the innermost of which holds [text]. */
		fun nested(count: Int, text: String): String =
			(1 until count).joinToString("") { "[${100 + it} 0 obj\n" } + "[" + text + "]".repeat(count)

		/** A document with [tables] tables of [entries] entries each, which take [width] bytes and lead nowhere. */
		fun entries(entries: Int, width: Int, tables: Int = 1): ByteArray {
			val out = ByteArrayOutputStream()
			out.write((HEADER + "1 0 obj\n<</Type/Catalog/Pages 2 0 R>>\nendobj\n").encodeToByteArray())
			var last: Int? = null
			repeat(tables) { index ->
				val start = out.size()
				val previous = last?.let { "/Prev $it" }.orEmpty()
				out.writeStream(
					10 + index, "/Type/XRef/Size 1000/Root 1 0 R/W[0 $width 0]/Index[1000 $entries]$previous",
					"\u0000".repeat(maxOf(1, width * entries)),
				)
				last = start
			}
			out.write("startxref\n$last\n%%EOF\n".encodeToByteArray())
			return out.toByteArray()
		}

		/** [document] with a new table at its end, which names all of its objects except those in [forgotten]. */
		fun rewritten(document: ByteArray, forgotten: Set<Int>): ByteArray {
			val text = document.toString(Charsets.ISO_8859_1)
			return (text + table(placesIn(text) - forgotten, start = text.length)).toByteArray(Charsets.ISO_8859_1)
		}
	}
}
