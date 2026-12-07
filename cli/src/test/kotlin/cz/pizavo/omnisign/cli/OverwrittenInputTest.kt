package cz.pizavo.omnisign.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.nio.file.AccessDeniedException
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createLinkPointingTo
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.writeText

/**
 * Verifies that [overwrittenInput] finds the input an output path names, however either is written, and none for
 * an output that leads to another file or to no file yet.
 *
 * The spec on symbolic links runs only where the system lets it make one, which Windows allows only with Developer
 * Mode or the right to make them, and the one on letters in another case only where the file system ignores case,
 * as it does on Windows and macOS.
 */
class OverwrittenInputTest : FunSpec({

	val root = tempdir().toPath()

	val links = try {
		root.resolve("probe-link").createSymbolicLinkPointingTo(root.resolve("probe-target")).deleteIfExists()
	} catch (_: Exception) {
		false
	}

	val ignoresCase = root.resolve("Probe.txt").also { it.writeText("probe") }.resolveSibling("PROBE.TXT").exists()

	/** Make the directory [name] under the spec's root, with a keystore and a PDF in it, and return it. */
	fun files(name: String): Path = root.resolve(name).createDirectories().also { dir ->
		dir.resolve("signer.p12").writeText("keystore")
		dir.resolve("in.pdf").writeText("document")
	}

	test("names no input without an output, nor for one that leads to another file or to none yet") {
		val dir = files("none")
		val inputs = mapOf("--keystore" to dir.resolve("signer.p12"), "--file" to dir.resolve("in.pdf"))

		overwrittenInput(null, inputs).shouldBeNull()
		overwrittenInput(dir.resolve("out.pdf"), inputs).shouldBeNull()
		overwrittenInput(dir.resolve("out.pdf").also { it.writeText("old") }, inputs).shouldBeNull()
	}

	test("names the input an output leads to by the name of its option, skipping the options not given") {
		val dir = files("same")
		val inputs = mapOf(
			"--vis-image" to null,
			"--file" to dir.resolve("in.pdf"),
			"--keystore" to dir.resolve("signer.p12"),
		)

		overwrittenInput(dir.resolve("signer.p12"), inputs) shouldBe "--keystore"
		overwrittenInput(dir.resolve("in.pdf"), inputs) shouldBe "--file"
	}

	test("names an input an output reaches through another spelling of its path") {
		val dir = files("spelling")
		dir.resolve("sub").createDirectories()
		val inputs = mapOf("--keystore" to dir.resolve("signer.p12"))

		overwrittenInput(dir.resolve("./signer.p12"), inputs) shouldBe "--keystore"
		overwrittenInput(dir.resolve("sub/../signer.p12"), inputs) shouldBe "--keystore"
	}

	test("names an input an output reaches through a directory that does not exist yet") {
		val dir = files("missing")

		overwrittenInput(dir.resolve("new/../signer.p12"), mapOf("--keystore" to dir.resolve("signer.p12"))) shouldBe
				"--keystore"
	}

	test("names an input an output reaches through another hard link to it") {
		val dir = files("hard")
		val link = dir.resolve("copy.p12").createLinkPointingTo(dir.resolve("signer.p12"))

		overwrittenInput(link, mapOf("--keystore" to dir.resolve("signer.p12"))) shouldBe "--keystore"
	}

	test("names an input an output reaches through a symbolic link").config(enabledIf = { links }) {
		val dir = files("symbolic")
		val link = dir.resolve("current.p12").createSymbolicLinkPointingTo(dir.resolve("signer.p12"))

		overwrittenInput(link, mapOf("--keystore" to dir.resolve("signer.p12"))) shouldBe "--keystore"
	}

	test("names an input an output spells in other letters where the file system ignores case").config(
		enabledIf = { ignoresCase },
	) {
		val dir = files("case")

		overwrittenInput(dir.resolve("SIGNER.P12"), mapOf("--keystore" to dir.resolve("signer.p12"))) shouldBe
				"--keystore"
	}

	test("compares the paths themselves, made absolute and normalized, where the file system cannot tell") {
		val dir = files("unknown")
		val inputs = mapOf("--keystore" to dir.resolve("signer.p12"))
		val refused: (Path, Path) -> Boolean = { path, _ -> throw AccessDeniedException("$path") }

		overwrittenInput(dir.resolve("sub/../signer.p12"), inputs, refused) shouldBe "--keystore"
		overwrittenInput(dir.resolve("out.pdf"), inputs, refused).shouldBeNull()
	}

	test("makes a relative output or input absolute before comparing, where the file system cannot tell") {
		val refused: (Path, Path) -> Boolean = { path, _ -> throw AccessDeniedException("$path") }
		val here = Path("").toAbsolutePath()

		overwrittenInput(Path("new/../signer.p12"), mapOf("--keystore" to here.resolve("signer.p12")), refused) shouldBe
				"--keystore"
		overwrittenInput(here.resolve("new/../in.pdf"), mapOf("--file" to Path("in.pdf")), refused) shouldBe "--file"
		overwrittenInput(Path("out.pdf"), mapOf("--file" to here.resolve("in.pdf")), refused).shouldBeNull()
	}
})
