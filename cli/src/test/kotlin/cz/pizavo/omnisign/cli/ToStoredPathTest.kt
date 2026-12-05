package cz.pizavo.omnisign.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import kotlin.io.path.Path

/**
 * Tests of [toStoredPath], which turns a path a command was given into the absolute, normalized
 * path the configuration keeps, so that other runs, the desktop app and scheduled renewals find the
 * same file whatever directory they start in.
 */
class ToStoredPathTest : FunSpec({

	val workingDirectory = Path("").toAbsolutePath()

	test("makes a relative path absolute against the working directory") {
		Path("certificates", "signer.pem").toStoredPath() shouldBe
			workingDirectory.resolve("certificates").resolve("signer.pem").toString()
	}

	test("drops the . and .. segments of a path") {
		Path("certificates", "..", "pki", ".", "signer.pem").toStoredPath() shouldBe
			workingDirectory.resolve("pki").resolve("signer.pem").toString()
	}

	test("keeps an absolute path as it is") {
		val absolute = tempdir().toPath().resolve("signer.pem")

		absolute.toStoredPath() shouldBe absolute.toString()
	}
})
