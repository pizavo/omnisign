package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSFloat
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNumber
import org.apache.pdfbox.cos.COSObject

/**
 * Verifies that an entry counts as a rectangle only when every program reads the same one from it, and is left as it is
 * otherwise.
 */
class RectangleEntryTest : FunSpec({

	/** An array of what each of [texts] is as a number in a PDF. */
	fun written(vararg texts: String) = COSArray(texts.map { COSNumber.get(it) })

	/** The left, lower, right and upper edge that every program reads from [entry], or `null`. */
	fun edges(entry: COSBase?): List<Float>? =
		entry.plainRectangle()?.let { listOf(it.lowerLeftX, it.lowerLeftY, it.upperRightX, it.upperRightY) }

	test("four numbers are a rectangle, whichever corners they name and however many digits they have") {
		val expected = listOf(50f, 400f, 150f, 420.5f)
		listOf(
			written("50", "400", "150", "420.5"), written("150", "420.50", "50.", "+400"),
			COSArray(listOf(COSObject(COSInteger.get(50)), COSInteger.get(400), COSInteger.get(150), COSFloat("420.5"))),
		).forEach { entry ->
			withClue(entry) {
				edges(entry) shouldBe expected
				(entry.asRectangle() as COSArray).toFloatArray().toList() shouldBe expected
			}
		}
		edges(written("-.5", "0", "10", "10")) shouldBe listOf(-0.5f, 0f, 10f, 10f)
	}

	test("what programs may read differently is no rectangle, and stays as it is") {
		listOf(
			written("50", "400", "150"), written("50", "400", "150", "420", "0"), written("5e1", "400", "150", "420"),
			written("50", "400", "150", "4.2E2"), COSArray(), COSInteger.ONE,
			COSArray(listOf(COSInteger.ONE, COSInteger.ONE, COSInteger.TWO, COSName.A)),
			COSArray(listOf(COSInteger.ONE, COSInteger.ONE, COSInteger.TWO, null)),
		).forEach { entry ->
			withClue(entry) {
				edges(entry).shouldBeNull()
				entry.asRectangle() shouldBeSameInstanceAs entry
			}
		}
		(null as COSBase?).asRectangle().shouldBeNull()
	}
})
