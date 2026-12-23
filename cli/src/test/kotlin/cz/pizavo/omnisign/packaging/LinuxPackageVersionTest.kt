package cz.pizavo.omnisign.packaging

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch

/**
 * Verifies that dpkg and rpm sort the DEB and RPM of a pre-release, of the CLI and the desktop app alike, before those
 * of its final release and after those of every release before it.
 *
 * Both packages of a pre-release carried the version of its final release, so apt and dnf took the final release for
 * installed already and left the pre-release in place. `gradle/package-versions.gradle.kts` now writes the pre-release
 * `1.5.0-pre.1` as `1.5.0~pre.1`. That script hands releases with their package versions to the spec as a system
 * property, in the order in which they have to be sorted, and the spec compares each two as both programs do.
 */
class LinuxPackageVersionTest : FunSpec({

	/** Return the version of the packages of each release the build script hands over, in its order. */
	fun packageVersions(): Map<String, String> = checkNotNull(
		System.getProperty("omnisign.test.linuxPackageVersions"),
	) {
		"omnisign.test.linuxPackageVersions is not set; run the test through the Gradle test task"
	}.split('|').associate { it.substringBefore('=') to it.substringAfter('=') }

	/** Compare two runs of digits as numbers of any length. An empty one counts as zero. */
	fun compareNumbers(left: String, right: String): Int {
		val (first, second) = listOf(left, right).map { it.trimStart('0') }
		return compareValuesBy(first, second, String::length, { it })
	}

	/** Return where dpkg sorts [char] outside a number: `~`, the end of the part, letters, everything else. */
	fun dpkgOrder(char: Char?): Int = when {
		char == '~' -> -1
		char == null || char.isDigit() -> 0
		char.isLetter() -> char.code
		else -> char.code + 256
	}

	/**
	 * Compare two versions without a revision as `verrevcmp` of dpkg does: a part without digits, character by
	 * character, and a number take turns until one of them differs.
	 */
	fun compareAsDpkg(left: String, right: String): Int {
		var (first, second) = left to right
		while (first.isNotEmpty() || second.isNotEmpty()) {
			while (first.firstOrNull()?.isDigit() == false || second.firstOrNull()?.isDigit() == false) {
				val order = dpkgOrder(first.firstOrNull()).compareTo(dpkgOrder(second.firstOrNull()))
				if (order != 0) return order
				first = first.drop(1)
				second = second.drop(1)
			}
			val order = compareNumbers(first.takeWhile(Char::isDigit), second.takeWhile(Char::isDigit))
			if (order != 0) return order
			first = first.dropWhile(Char::isDigit)
			second = second.dropWhile(Char::isDigit)
		}
		return 0
	}

	/**
	 * Compare two versions as `rpmvercmp` of rpm does: a `~` sorts first, other separators only end a segment, a
	 * number is newer than letters, and where all segments are equal, the version with more of them is newer.
	 */
	fun compareAsRpm(left: String, right: String): Int {
		val segment = Regex("~|[0-9]+|[A-Za-z]+")
		var (first, second) = listOf(left, right).map { segment.findAll(it).map(MatchResult::value).toList() }
		while (first.isNotEmpty() && second.isNotEmpty()) {
			val (a, b) = first.first() to second.first()
			val order = when {
				a == "~" || b == "~" -> (b == "~").compareTo(a == "~")
				a.first().isDigit() && b.first().isDigit() -> compareNumbers(a, b)
				a.first().isDigit() || b.first().isDigit() -> a.first().isDigit().compareTo(b.first().isDigit())
				else -> a.compareTo(b)
			}
			if (order != 0) return order
			first = first.drop(1)
			second = second.drop(1)
		}
		val aheadOfTheEnd = (first + second).firstOrNull() == "~"
		return if (aheadOfTheEnd) second.size.compareTo(first.size) else first.size.compareTo(second.size)
	}

	/** Check with [compare] that every version of [versions] is older than all that follow it. */
	fun checkOrder(versions: List<String>, compare: (String, String) -> Int) = assertSoftly {
		versions.forEachIndexed { index, older ->
			versions.drop(index + 1).forEach { newer ->
				withClue("$older before $newer") {
					compare(older, newer) shouldBeLessThan 0
				}
			}
		}
	}

	test("a final release keeps its version") {
		val releases = packageVersions().filterKeys { '-' !in it }

		releases.keys shouldContain "1.24.0"
		releases shouldBe releases.keys.associateWith { it }
	}

	test("a pre-release carries its suffix after a tilde") {
		packageVersions()["1.24.0-pre.10"] shouldBe "1.24.0~pre.10"
		packageVersions()["1.24.0-hot-fix.1"] shouldBe "1.24.0~hot.fix.1"
	}

	test("every version is valid in a DEB without a revision and in an RPM") {
		packageVersions().values.forEach { it shouldMatch "[0-9][0-9A-Za-z.~]*" }
	}

	test("dpkg sorts the packages by release") {
		checkOrder(listOf("1.0~~", "1.0~~a", "1.0~", "1.0", "1.0a", "1.0.1", "1.0.10"), ::compareAsDpkg)
		checkOrder(packageVersions().values.toList(), ::compareAsDpkg)
	}

	test("rpm sorts the packages by release") {
		checkOrder(listOf("1.0~rc1", "1.0~rc2", "1.0~rc10", "1.0", "1.0a", "1.0.1", "1.0.10"), ::compareAsRpm)
		checkOrder(packageVersions().values.toList(), ::compareAsRpm)
	}
})
