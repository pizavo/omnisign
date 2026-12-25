package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.cos.COSString

/**
 * Verifies that a [NameTree] gives every name in every part of the tree once, with what stands behind it.
 */
class NameTreeTest : FunSpec({

	/** A part of the tree with [names], each followed by what it stands for, and with [kids]. */
	fun part(names: List<COSBase?>, vararg kids: COSBase) = COSDictionary().apply {
		setItem(COSName.NAMES, COSArray(names))
		setItem(COSName.KIDS, COSArray(kids.toList()))
	}

	/** What the tree from [root] gives to a reader that may use [most] bytes. */
	fun read(root: COSDictionary?, most: Long = Long.MAX_VALUE): List<Pair<COSBase?, COSBase?>> = buildList {
		NameTree(root).forEach(ObjectMeter(most)) { name, value, _ -> add(name to value) }
	}

	val a = COSString("a")
	val b = COSString("b")
	val file = COSObject(COSInteger.TWO, COSObjectKey(7, 0))

	test("all names of the tree are there, and what they stand for is left as it is") {
		val root = part(listOf(a, file), part(listOf(b, COSInteger.ONE)), COSInteger.ONE)

		read(root) shouldContainExactly listOf(a to file, b to COSInteger.ONE)
	}

	test("a name without anything behind it is left out, and one that is no string is not") {
		read(part(listOf(COSName.A, COSInteger.ONE, b))) shouldContainExactly listOf(COSName.A to COSInteger.ONE)
		read(COSDictionary()).shouldBeEmpty()
		read(null).shouldBeEmpty()
	}

	test("a name that lies outside the limits of its part, or of one above that, is not reached by who looks for it") {
		/** [part] of the tree, which gives the names from [first] to [last] for its own. */
		fun limited(part: COSDictionary, vararg limits: COSBase) =
			part.apply { setItem(COSName.LIMITS, COSArray(limits.toList())) }

		/** The names in the tree from [root] that somebody who looks for them finds. */
		fun reached(root: COSDictionary) = buildList {
			NameTree(root).forEach(ObjectMeter(Long.MAX_VALUE)) { name, _, isReached ->
				if (isReached) add((name as? COSString)?.string)
			}
		}
		val c = COSString("c")

		/** A part of the tree with all three names. */
		fun all() = part(listOf(a, file, b, file, c, file))

		reached(all()) shouldContainExactly listOf("a", "b", "c")
		reached(limited(all(), b, b)) shouldContainExactly listOf("a", "b", "c")
		reached(part(emptyList(), limited(all(), a, b))) shouldContainExactly listOf("a", "b")
		reached(part(emptyList(), limited(all(), b, c))) shouldContainExactly listOf("b", "c")
		listOf(listOf(a, c) to listOf(b, b), listOf(b, b) to listOf(a, c)).forEach { (inner, outer) ->
			val between = part(emptyList(), limited(all(), *inner.toTypedArray()))
			reached(part(emptyList(), limited(between, *outer.toTypedArray()))) shouldContainExactly listOf("b")
		}
		reached(part(emptyList(), limited(all(), COSString("Z"), COSString(byteArrayOf(-1))))) shouldContainExactly
			listOf("a", "b", "c")
		listOf(emptyArray(), arrayOf(a), arrayOf(COSInteger.ONE, COSInteger.ONE)).forEach { limits ->
			reached(part(emptyList(), limited(all(), *limits))) shouldContainExactly listOf("a", "b", "c")
		}
		reached(part(emptyList(), limited(part(listOf(COSName.A, file)), b, c))) shouldContainExactly listOf(null)
	}

	test("a part of the tree that lies within itself is read once") {
		val root = part(listOf(a, COSInteger.ONE))
		root.getCOSArray(COSName.KIDS).add(root)

		read(root) shouldContainExactly listOf(a to COSInteger.ONE)
	}

	test("each name and each part of the tree counts") {
		read(part(listOf(a, file, b, file)), most = 384).size shouldBe 2
		shouldThrow<ObjectsTooLargeException> { read(part(listOf(a, file, b, file)), most = 383) }
		shouldThrow<ObjectsTooLargeException> { read(part(emptyList(), part(emptyList()), COSInteger.ONE), most = 383) }
	}
})
