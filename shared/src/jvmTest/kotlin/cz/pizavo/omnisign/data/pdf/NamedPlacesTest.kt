package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSBoolean
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString

/**
 * Verifies that [NamedPlaces] finds every place that a document has under a name, wherever it keeps them.
 */
class NamedPlacesTest : FunSpec({

	/** A part of the tree of names with [names], each followed by its place, and with [kids]. */
	fun part(names: List<COSBase>, vararg kids: COSBase) = COSDictionary().apply {
		setItem(COSName.NAMES, COSArray(names))
		setItem(COSName.KIDS, COSArray(kids.toList()))
	}

	/** A catalog whose tree of names begins with [root]. */
	fun catalog(root: COSBase) = COSDictionary().apply {
		setItem(COSName.NAMES, COSDictionary().apply { setItem(COSName.DESTS, root) })
	}

	/** The list of [names], each of which stands for its position. */
	fun named(vararg names: String): List<COSBase> =
		names.flatMapIndexed { index, name -> listOf(COSString(name), COSInteger.get(index.toLong())) }

	/** The numbers under [name] in the document with [catalog]. */
	fun under(name: COSBase?, catalog: COSDictionary): List<Int> =
		NamedPlaces(catalog).under(name).map { (it as COSInteger).intValue() }

	test("a place is found in every part of the tree, and in the dictionary of older documents") {
		val root = part(named("a", "b"), part(named("c", "b", "d")), COSInteger.ONE)
		val older = catalog(root).apply {
			setItem(COSName.DESTS, COSDictionary().apply { setItem("d", COSInteger.get(9)) })
		}

		under(COSString("a"), catalog(root)) shouldContainExactly listOf(0)
		under(COSString("b"), catalog(root)) shouldContainExactly listOf(1, 1)
		under(COSName.getPDFName("d"), older) shouldContainExactly listOf(9, 2)
		under(COSString("e"), older).shouldBeEmpty()
		under(COSInteger.ONE, older).shouldBeEmpty()
		under(null, older).shouldBeEmpty()
		under(COSString("a"), COSDictionary()).shouldBeEmpty()
	}

	test("a place that a program does not find by the limits of its part of the tree is marked") {
		val part = part(named("a", "b"))
		part.setItem(COSName.LIMITS, COSArray(listOf(COSString("b"), COSString("c"))))
		val places = NamedPlaces(catalog(part(named("a"), part)))

		places.under(COSString("a")) shouldContainExactly listOf(COSInteger.ZERO, COSInteger.ZERO, COSBoolean.FALSE)
		places.under(COSString("b")) shouldContainExactly listOf(COSInteger.ONE)
	}

	test("a name without a place, and a tree that names itself, do no harm") {
		val root = part(named("a") + COSString("b"))
		root.getCOSArray(COSName.KIDS).add(root)

		under(COSString("a"), catalog(root)) shouldContainExactly listOf(0)
		under(COSString("b"), catalog(root)).shouldBeEmpty()
	}

	test("many parts of the tree that share one long list are refused before that fills the memory") {
		val shared = part(named(*Array(1_000) { "a" })).getCOSArray(COSName.NAMES)
		val parts = Array(1_000) { COSDictionary().apply { setItem(COSName.NAMES, shared) } }
		val budget = UnpackingBudget(UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 1_000_000))

		budget.during { under(COSString("a"), catalog(part(named("a")))) shouldContainExactly listOf(0) }
		budget.during {
			shouldThrow<ObjectsTooLargeException> { under(COSString("a"), catalog(part(emptyList(), *parts))) }
		}
		budget.exceeded shouldBe true
	}
})
