package cz.pizavo.omnisign.data.pdf

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies the arithmetic of [UnpackingLimits]: what the streams of a document may unpack to and what its objects may
 * take grow with its size, up to the most there may be, and the objects never take more than a part of the memory.
 */
class UnpackingLimitsTest : FunSpec({

	val mebibyte = 1024L * 1024

	/** The limits for a document of [mebibytes], in a program with enough memory for any. */
	fun limits(mebibytes: Long) = UnpackingLimits.forDocument(mebibytes * mebibyte, memory = 4096 * mebibyte)

	test("a document may unpack to a mebibyte and sixteen times its size, in one stream or in many") {
		limits(0) shouldBe UnpackingLimits(mebibyte, mebibyte, 64 * mebibyte)
		limits(1) shouldBe UnpackingLimits(17 * mebibyte, 17 * mebibyte, 192 * mebibyte)
	}

	test("no document may unpack to more than 128 MiB in one stream and 256 MiB in all, nor take 512 MiB for objects") {
		limits(10) shouldBe UnpackingLimits(128 * mebibyte, 161 * mebibyte, 512 * mebibyte)
		limits(1024) shouldBe UnpackingLimits(128 * mebibyte, 256 * mebibyte, 512 * mebibyte)
	}

	test("the objects may take a quarter of the memory of the program at most") {
		UnpackingLimits.forDocument(0, memory = 100 * mebibyte).objects shouldBe 25 * mebibyte
		UnpackingLimits.forDocument(mebibyte, memory = 400 * mebibyte).objects shouldBe 100 * mebibyte
		UnpackingLimits.forDocument(10 * mebibyte).objects shouldBe
			minOf(512 * mebibyte, Runtime.getRuntime().maxMemory() / 4)
	}
})
