package cz.pizavo.omnisign.domain.model.value

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies [byteSizeText]: a size is written as a whole number of the largest binary unit it is a whole number of, or
 * of which it comes to ten or more, rounded down, and in bytes when no unit fits, so that an upload limit written so
 * is never more than the limit.
 */
class ByteSizeTextTest : FunSpec({

	val kib = 1L shl 10
	val mib = 1L shl 20
	val gib = 1L shl 30

	test("a whole number of a unit is written in the largest such unit") {
		byteSizeText(100 * mib) shouldBe "100 MB"
		byteSizeText(50 * mib) shouldBe "50 MB"
		byteSizeText(gib) shouldBe "1 GB"
		byteSizeText(3 * gib) shouldBe "3 GB"
		byteSizeText(mib) shouldBe "1 MB"
		byteSizeText(kib) shouldBe "1 KB"
	}

	test("a size that is no whole number of a unit is written in the next unit down that it is a whole number of") {
		byteSizeText(mib + mib / 2) shouldBe "1536 KB"
		byteSizeText(gib + gib / 2) shouldBe "1536 MB"
	}

	test("a size of ten units or more is rounded down to a whole number of them, never up") {
		byteSizeText(10 * mib + 1) shouldBe "10 MB"
		byteSizeText(100 * mib - 1) shouldBe "99 MB"
		byteSizeText(10_000_000) shouldBe "9765 KB"
		byteSizeText(10 * kib + 1) shouldBe "10 KB"
	}

	test("a size under ten units that is no whole number of them is written in the next unit down") {
		byteSizeText(10 * mib - 1) shouldBe "10239 KB"
		byteSizeText(9 * gib + 1) shouldBe "9216 MB"
	}

	test("a size that no unit fits is written in bytes") {
		byteSizeText(0) shouldBe "0 B"
		byteSizeText(1) shouldBe "1 B"
		byteSizeText(kib - 1) shouldBe "1023 B"
		byteSizeText(10 * kib - 1) shouldBe "10239 B"
	}
})
