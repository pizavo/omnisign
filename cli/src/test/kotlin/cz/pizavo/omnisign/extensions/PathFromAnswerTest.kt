package cz.pizavo.omnisign.extensions

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * Behavioral tests for [pathFromAnswer], which reads the path a user types or pastes at a prompt of the
 * trusted list wizard.
 *
 * Windows' Copy as path, and a terminal a file is dropped on, wrap a path with spaces in quotes, and the
 * terminals of Linux and macOS escape its spaces and brackets with backslashes instead. The path the
 * answer names has neither, or no file is found under it. Windows keeps every backslash, its separator.
 */
class PathFromAnswerTest : FunSpec({

	test("takes a path in double quotes, with spaces around them, without the quotes") {
		pathFromAnswer("  \"C:\\Users\\me\\My PKI\\ca.pem\"  ", backslashEscapes = false) shouldBe
			"C:\\Users\\me\\My PKI\\ca.pem"
	}

	test("takes a path in single quotes without the quotes, and keeps the backslashes inside them") {
		pathFromAnswer("'/home/me/My PKI/a\\b.pem'", backslashEscapes = true) shouldBe "/home/me/My PKI/a\\b.pem"
	}

	test("keeps quotes that do not match") {
		pathFromAnswer("\"/home/me/ca.pem'", backslashEscapes = false) shouldBe "\"/home/me/ca.pem'"
	}

	test("keeps a single quote character as it is") {
		pathFromAnswer("\"", backslashEscapes = false) shouldBe "\""
	}

	test("reads a pair of quotes with nothing between them as an empty path") {
		pathFromAnswer("''", backslashEscapes = false) shouldBe ""
	}

	test("keeps a path between matching characters that are not quotes") {
		pathFromAnswer("x/ca.pem x", backslashEscapes = false) shouldBe "x/ca.pem x"
	}

	test("reads the characters a backslash escapes where a backslash escapes, as on Linux and macOS") {
		pathFromAnswer("/Users/me/My\\ PKI\\ \\(old\\)/ca.pem", backslashEscapes = true) shouldBe
			"/Users/me/My PKI (old)/ca.pem"
	}

	test("keeps every backslash where it is a separator, as on Windows") {
		pathFromAnswer(" C:\\Users\\me\\ca.pem ", backslashEscapes = false) shouldBe "C:\\Users\\me\\ca.pem"
	}

	test("reads backslashes as the platform's separator makes them by default") {
		pathFromAnswer("My\\ PKI") shouldBe if (File.separatorChar == '/') "My PKI" else "My\\ PKI"
	}
})
