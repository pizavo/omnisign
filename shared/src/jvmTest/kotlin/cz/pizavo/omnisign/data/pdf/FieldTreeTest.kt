package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName

/**
 * Verifies that [FieldTree] finds the fields that list an annotation or a field, however the form lists them.
 */
class FieldTreeTest : FunSpec({

	/** A field that is told apart by [name] and lists [parts]. */
	fun field(name: String, vararg parts: COSBase) = COSDictionary().apply {
		setString(COSName.T, name)
		if (parts.isNotEmpty()) setItem(COSName.KIDS, COSArray(parts.toList()))
	}

	/** The names of the fields above [part] in a form with [fields]. */
	fun above(part: COSDictionary, vararg fields: COSBase): List<String?> =
		FieldTree(COSDictionary().apply { setItem(COSName.FIELDS, COSArray(fields.toList())) }).above(part)
			.map { it.getString(COSName.T) }

	val part = field("part")

	test("all fields that list a part directly or through others are above it, the nearest first") {
		above(part, field("top", field("between", part)), field("other")) shouldContainExactly listOf("between", "top")
		above(part, field("one", part), field("two", part)) shouldContainExactly listOf("one", "two")
	}

	test("nothing is above a part that no field lists, nor in a document without a form") {
		above(part, part).shouldBeEmpty()
		above(part, field("other", COSInteger.ONE), COSInteger.ONE).shouldBeEmpty()
		FieldTree(null).above(part).shouldBeEmpty()
	}

	test("fields that list each other are there once") {
		val first = field("first", part)
		first.getCOSArray(COSName.KIDS).add(field("second", first))

		above(part, first) shouldContainExactly listOf("first", "second")
	}

	test("all that the form lists, directly or through others, is there once") {
		val top = field("top", field("between", part), part)
		val form = COSDictionary().apply { setItem(COSName.FIELDS, COSArray(listOf(top, part, COSInteger.ONE))) }

		FieldTree(form).all.map { it.getString(COSName.T) } shouldContainExactlyInAnyOrder
			listOf("top", "between", "part")
		FieldTree(null).all.shouldBeEmpty()
	}

	test("many fields that share one long list are refused before that fills the memory") {
		val shared = COSArray(List(1_000) { field("part") })
		val fields = Array(1_000) { field("field").apply { setItem(COSName.KIDS, shared) } }
		val budget = UnpackingBudget(UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 1_000_000))

		budget.during { above(part, field("one", part)) shouldContainExactly listOf("one") }
		budget.during { shouldThrow<ObjectsTooLargeException> { above(part, *fields) } }
		budget.exceeded shouldBe true
	}

	test("what is in a shared list and is no field counts like one, as it has to be looked at each time") {
		val shared = COSArray(List(1_000) { COSInteger.ONE })
		val fields = Array(1_000) { field("field").apply { setItem(COSName.KIDS, shared) } }
		val budget = UnpackingBudget(UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 1_000_000))

		budget.during { shouldThrow<ObjectsTooLargeException> { above(part, *fields) } }
	}
})
