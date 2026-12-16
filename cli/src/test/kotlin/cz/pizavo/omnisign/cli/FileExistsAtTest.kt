package cz.pizavo.omnisign.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * Behavioural tests for [fileExistsAt], which `config show` and `config pkcs11 list` ask whether a
 * registered PKCS#11 library is still there.
 *
 * It answers as `java.io.File.exists` did before the commands moved to `kotlin.io.path`: a path that
 * names nothing, an empty one and one the file system cannot take give `false`, where `Path("")` would
 * stand for the current directory and an invalid path would throw and fail the command.
 */
class FileExistsAtTest : FunSpec({

	val directory = tempdir()

	test("finds a file and a directory that exist") {
		val file = File(directory, "library.so").also { it.writeText("") }

		fileExistsAt(file.absolutePath) shouldBe true
		fileExistsAt(directory.absolutePath) shouldBe true
	}

	test("finds nothing at a path that names nothing") {
		fileExistsAt(File(directory, "missing.so").absolutePath) shouldBe false
	}

	test("finds nothing at an empty path, though it would stand for the current directory") {
		fileExistsAt("") shouldBe false
	}

	test("finds nothing at a path the file system cannot take, rather than failing") {
		fileExistsAt("bad${Char(0)}name.so") shouldBe false
	}
})
