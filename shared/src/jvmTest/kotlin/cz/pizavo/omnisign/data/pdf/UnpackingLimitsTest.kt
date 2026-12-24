package cz.pizavo.omnisign.data.pdf

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies the arithmetic of [UnpackingLimits]: what the streams of a document may unpack to grows with its size, from
 * a mebibyte up to the most there may be.
 */
class UnpackingLimitsTest : FunSpec({

	val mebibyte = 1024L * 1024

	test("a document may unpack to a mebibyte and sixteen times its size, in one stream or in many") {
		UnpackingLimits.forDocument(0) shouldBe UnpackingLimits(mebibyte, mebibyte)
		UnpackingLimits.forDocument(mebibyte) shouldBe UnpackingLimits(17 * mebibyte, 17 * mebibyte)
	}

	test("no document may unpack to more than 128 MiB in one stream and 256 MiB in all") {
		UnpackingLimits.forDocument(10 * mebibyte) shouldBe UnpackingLimits(128 * mebibyte, 161 * mebibyte)
		UnpackingLimits.forDocument(1024 * mebibyte) shouldBe UnpackingLimits(128 * mebibyte, 256 * mebibyte)
	}
})
