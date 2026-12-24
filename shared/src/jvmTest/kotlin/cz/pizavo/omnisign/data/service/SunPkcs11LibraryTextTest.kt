package cz.pizavo.omnisign.data.service

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.random.Random

/**
 * Verifies that the JDK reads each path [sunPkcs11LibraryText] writes into a SunPKCS#11 configuration back unchanged,
 * by giving the configuration to the JDK's own parser ([libraryReadBySunPkcs11]), which loads no library. The system
 * property that stands for a `$` is cleared before each test, so that no test reads one that another left behind.
 */
class SunPkcs11LibraryTextTest : FunSpec({

	/** What the JDK reads as the library of a configuration that names [path], between a name and a slot. */
	fun readBack(path: String) =
		libraryReadBySunPkcs11("--name = Card\nlibrary = \"${sunPkcs11LibraryText(path)}\"\nslot = 1")

	beforeTest { System.clearProperty("omnisign.pkcs11.dollar") }

	for ((description, path) in listOf(
		"folders whose names start with an n" to
			"C:\\Program Files\\nCipher\\nfast\\toolkits\\pkcs11\\cknfast-64.dll",
		"a network share" to "\\\\server\\share\\new.dll",
		"a space, brackets, a percent sign, a semicolon and a number sign" to
			"C:\\Program Files (x86)\\100 % new; #1\\token.dll",
		"letters outside ASCII" to "C:\\Users\\Tomáš Němec\\nová karta\\漢字\\token.dll",
		"folders whose names are octal digits" to "C:\\134\\042\\12\\new.dll",
		"slashes in a Windows path" to "C:/Program Files/nCipher/token.dll",
		"dollar signs" to "C:\\\$Recycle\\n\$\\\$1\\token\$.dll",
		"the name of a system property that is set" to "C:\\\${user.home}\\new.dll",
		"the name of a system property that is not set" to "/opt/\${prefix}/lib/token.so",
		"the separator the JDK writes for a name" to "/opt/a\${/}b/token.so",
		"names in double braces" to "/opt/\${{user.home}}/\${{x/token.so",
		"a name that never ends" to "/opt/\$\${\${user.home/token.so",
		"the folder SunPKCS#11 drops" to "/opt/\$ISA/\$ISA/lib/\$ISA/token.so",
		"double quotes, backslashes and an apostrophe" to "/opt/a \"quoted\" name/back\\new\\\\it's.so",
		"line breaks and a tab" to "/opt/line\nfeed,\r\nreturn and\ttab.so",
	)) {
		test("the JDK reads a path back unchanged that holds $description") {
			readBack(path) shouldBe path
		}
	}

	test("the JDK reads any mix of the characters it treats specially back unchanged") {
		val parts = listOf(
			"\\", "\\n", "n", "/", "$", "{", "}", "\${", "/\$ISA/", "\$ISA", "user.home", "\"", "\n", "\r", "\t",
			"#", ";", "%", "=", "'", " ", "1", "3", "4", "0", "á", "漢",
		)
		val random = Random(seed = 1)

		repeat(5_000) {
			val path = "/" + List(random.nextInt(1, 12)) { parts.random(random) }.joinToString("")

			withClue("\"$path\"") { readBack(path) shouldBe path }
		}
	}
})
