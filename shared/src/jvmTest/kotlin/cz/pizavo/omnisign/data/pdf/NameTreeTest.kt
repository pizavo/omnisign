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
		NameTree(root).forEach(ObjectMeter(most)) { name, value -> add(name to value) }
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
