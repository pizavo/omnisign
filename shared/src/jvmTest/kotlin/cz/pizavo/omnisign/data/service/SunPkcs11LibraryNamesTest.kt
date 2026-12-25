package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.file.windowsShortPath
import cz.pizavo.omnisign.data.loggedText
import cz.pizavo.omnisign.data.util.windowsAnsiCodePage
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import java.io.File
import kotlin.io.path.isSameFileAs

/**
 * Verifies the name [SunPkcs11LibraryNames] gives a PKCS#11 library: its path wherever the JDK can hand that to
 * Windows, which reads it in the code page of the process, and otherwise its short path, unless Windows keeps none.
 *
 * The code page and the short names are the ones each test gives, on every system, and the libraries are empty files,
 * which nothing loads. Two tests ask Windows itself, and run there only.
 */
class SunPkcs11LibraryNamesTest : FunSpec({

	val onWindows = System.getProperty("os.name").startsWith("Windows")

	/** An empty file standing in for a library, in a folder named [folder]. */
	fun libraryIn(folder: String): File =
		tempdir().resolve(folder).apply { mkdirs() }.resolve("token.dll").apply { writeText("") }

	/** The files whose short path was asked for. */
	val asked = mutableListOf<File>()

	/** The names of libraries on a Windows whose code page is [codePage], and which gives any file [shortPath]. */
	fun names(codePage: Int, shortPath: String?) = SunPkcs11LibraryNames(
		onWindows = true,
		ansiCodePage = { codePage },
		shortPath = { asked += it; shortPath },
	)

	beforeTest { asked.clear() }

	for ((codePage, folder) in listOf(
		1250 to "Jiří", 1252 to "José", 1251 to "Карта", 932 to "カード", 65001 to "Karta \uD83D\uDE00",
	)) {
		test("a library in the folder $folder is loaded by its short path in code page $codePage") {
			val library = libraryIn(folder)

			names(codePage, "C:\\USERS\\JI10BB~1\\token.dll").loadableName(library.path) shouldBe
				"C:\\USERS\\JI10BB~1\\token.dll"
			asked shouldContainExactly listOf(library)
		}
	}

	for ((codePage, folder) in listOf(1250 to "Program Files (x86) ~\u007F", 65001 to "Jiří", 65001 to "カード")) {
		test("a library in the folder $folder is loaded by its path in code page $codePage") {
			val library = libraryIn(folder)

			names(codePage, "C:\\SHORT~1\\token.dll").loadableName(library.path) shouldBe library.path
			asked.shouldBeEmpty()
		}
	}

	for (shortPath in listOf(null, "C:\\Users\\Jiří\\TOKEN~1.DLL")) {
		test("a library whose short path is $shortPath has no name the JDK can load") {
			names(1250, shortPath).loadableName(libraryIn("Jiří").path) shouldBe null
		}
	}

	test("a library that does not exist keeps its path, so that the JDK says that it does not exist") {
		val missing = tempdir().resolve("Jiří").resolve("token.dll").path

		names(1250, null).loadableName(missing) shouldBe missing
	}

	test("a library is loaded by its path on every other system, without a look at a code page or a short path") {
		val library = libraryIn("Jiří").path
		val names = SunPkcs11LibraryNames(
			onWindows = false,
			ansiCodePage = { error("There is no code page") },
			shortPath = { error("There are no short paths") },
		)

		names.loadableName(library) shouldBe library
	}

	test("the log names a library without a loadable name once") {
		val first = libraryIn("Jiří").path
		val second = libraryIn("Jiří").path
		val names = names(1250, null)

		val logged = loggedText(SunPkcs11LibraryNames::class) {
			repeat(3) { names.loadableName(first) }
			names.loadableName(second)
		}

		listOf(first, second).map { logged.split("'$it'").size - 1 } shouldBe listOf(1, 1)
	}

	test("a library whose path Java refuses has no name the JDK can load").config(enabledIf = { onWindows }) {
		val names = SunPkcs11LibraryNames(onWindows = true, ansiCodePage = { 1250 })
		val library = libraryIn("Jiří").path + " "

		if (File(library).exists()) names.loadableName(library) shouldBe null
		shouldThrow<IllegalStateException> { names.requireLoadableName(library) }
	}

	test("Windows tells the code page that Java reads the names of files in").config(enabledIf = { onWindows }) {
		val encoding = System.getProperty("sun.jnu.encoding")

		windowsAnsiCodePage() shouldBe if (encoding == "UTF-8") 65001 else encoding.filter { it.isDigit() }.toInt()
	}

	test("the short path of a file names the same file").config(enabledIf = { onWindows }) {
		val library = libraryIn("Karta \uD83D\uDE00 Jiří").toPath()

		val shortPath = windowsShortPath(library).shouldNotBeNull()

		shortPath shouldMatch Regex("[A-Za-z]:\\\\.*\\.dll", RegexOption.IGNORE_CASE)
		File(shortPath).toPath().isSameFileAs(library) shouldBe true
		windowsShortPath(library.resolveSibling("missing.dll")) shouldBe null
	}
})
