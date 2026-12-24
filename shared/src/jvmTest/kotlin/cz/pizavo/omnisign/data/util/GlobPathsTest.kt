package cz.pizavo.omnisign.data.util

import cz.pizavo.omnisign.data.file.withPlaceholder
import cz.pizavo.omnisign.data.file.withSocketFile
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.nio.file.FileSystems
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.div
import kotlin.io.path.exists

/**
 * Verifies [isAbsoluteGlobRoot] accepts absolute-rooted globs and rejects relative ones, that
 * [globRootAndTail] keeps the separator of a drive or file system root a glob starts from, that
 * [absolutizeGlob] resolves a relative glob against a base directory while leaving the wildcard tail
 * intact, and that [renewalGlobMatcher] and [globSelects] let a recursive segment match no
 * directory, as the renewal run and the desktop's renewal offer both rely on. Each of them reads a
 * path written as a glob ([literalRenewalGlob]) as that path, whatever brackets its names hold, and
 * [globSelects] takes a pattern the platform cannot parse as the existing file it names, as a run
 * does. Uses the current
 * platform's notion of "absolute" and its case rules (via the JDK), and asks the file system first
 * whether it ignores letter case, whether it may create symbolic links and whether it gives folders
 * Windows short names, so the assertions hold on any OS; a test that needs a link, a short name or
 * a drive letter no volume uses is skipped where there is none. File systems of other kinds are
 * stood in for through the lookup [globSelects] can be given, which also shows the paths it asks
 * about.
 */
class GlobPathsTest : FunSpec({

	val absoluteRoot = Path("").toAbsolutePath().toString()
	val base = tempdir().toPath()
	val baseSlash = base.toString().replace('\\', '/')
	val fileSystem = FileSystems.getDefault()
	val isWindows = System.getProperty("os.name", "").startsWith("Windows")
	val ignoresCase = run {
		(base / "CaseProbe").createDirectories()
		(base / "caseprobe").exists()
	}
	val canLink = runCatching {
		(base / "link-probe").createSymbolicLinkPointingTo((base / "link-probe-target").createDirectories())
	}.isSuccess
	val hasShortNames = run {
		(base / "Long Folder Name").createDirectories()
		(base / "LONGFO~1").exists()
	}
	val freeDrive = if (isWindows) {
		('Z' downTo 'D').firstOrNull { letter ->
			fileSystem.rootDirectories.none { it.toString().first().uppercaseChar() == letter }
		}
	} else {
		null
	}

	test("accepts an absolute-rooted glob") {
		isAbsoluteGlobRoot("$absoluteRoot/**/*.pdf").shouldBeTrue()
	}

	test("accepts an absolute literal path with no wildcard") {
		isAbsoluteGlobRoot("$absoluteRoot/doc.pdf").shouldBeTrue()
	}

	test("rejects a relative glob") {
		isAbsoluteGlobRoot("docs/**/*.pdf").shouldBeFalse()
	}

	test("rejects a wildcard-only glob") {
		isAbsoluteGlobRoot("*.pdf").shouldBeFalse()
	}

	test("accepts glob patterns the platform can parse") {
		isParseableGlob("$absoluteRoot/**/*.pdf").shouldBeTrue()
		isParseableGlob("$absoluteRoot/doc-?.pdf").shouldBeTrue()
		isParseableGlob("$absoluteRoot/doc.pdf").shouldBeTrue()
	}

	test("rejects a pattern whose brackets or braces are left open") {
		isParseableGlob("$absoluteRoot/[.pdf").shouldBeFalse()
		isParseableGlob("$absoluteRoot/{a,b.pdf").shouldBeFalse()
	}

	test("rejects an unparseable pattern the absolute-root check accepts") {
		val glob = "$absoluteRoot/[.pdf"
		isAbsoluteGlobRoot(glob).shouldBeTrue()
		isParseableGlob(glob).shouldBeFalse()
	}

	test("leaves an already-absolute glob unchanged") {
		absolutizeGlob("$baseSlash/sub/*.pdf", base) shouldBe "$baseSlash/sub/*.pdf"
	}

	test("resolves a leading-dot glob against the base") {
		absolutizeGlob("./*.pdf", base) shouldBe "$baseSlash/*.pdf"
	}

	test("resolves a wildcard-only glob against the base") {
		absolutizeGlob("*.pdf", base) shouldBe "$baseSlash/*.pdf"
	}

	test("resolves a recursive glob, keeping the tail") {
		absolutizeGlob("**/*.pdf", base) shouldBe "$baseSlash/**/*.pdf"
	}

	test("resolves a relative subdirectory glob") {
		absolutizeGlob("docs/*.pdf", base) shouldBe "$baseSlash/docs/*.pdf"
	}

	test("does not split a partial-segment wildcard into a directory") {
		absolutizeGlob("report-*.pdf", base) shouldBe "$baseSlash/report-*.pdf"
	}

	test("resolves a relative literal file with no wildcard") {
		absolutizeGlob("report.pdf", base) shouldBe "$baseSlash/report.pdf"
	}

	test("produces an absolute-rooted glob the add command will accept") {
		isAbsoluteGlobRoot(absolutizeGlob("./**/*.pdf", base)).shouldBeTrue()
	}

	test("splits a wildcard glob into the directory it is rooted in and its pattern") {
		globRootAndTail("/docs/**/*.pdf") shouldBe ("/docs" to "**/*.pdf")
		globRootAndTail("C:\\Docs\\sub\\report-*.pdf") shouldBe ("C:/Docs/sub" to "report-*.pdf")
		globRootAndTail("/docs/a?.pdf") shouldBe ("/docs" to "a?.pdf")
		globRootAndTail("/docs/[ab].pdf") shouldBe ("/docs" to "[ab].pdf")
		globRootAndTail("/docs/{a,b}.pdf") shouldBe ("/docs" to "{a,b}.pdf")
	}

	test("keeps the separator of a root a glob starts from") {
		globRootAndTail("/*.pdf") shouldBe ("/" to "*.pdf")
		globRootAndTail("\\**\\*.pdf") shouldBe ("/" to "**/*.pdf")
		globRootAndTail("C:\\**\\*.pdf") shouldBe ("C:/" to "**/*.pdf")
		globRootAndTail("z:/report-*.pdf") shouldBe ("z:/" to "report-*.pdf")
	}

	test("resolves a glob that starts with a separator against the root of the base's drive") {
		val driveRoot = base.root.toString().replace('\\', '/')
		absolutizeGlob("\\*.pdf", base) shouldBe "${driveRoot}*.pdf"
		absolutizeGlob("\\**\\*.pdf", base) shouldBe "${driveRoot}**/*.pdf"
	}

	test("selects a file through a glob rooted at the root of its drive") {
		val rootGlob = "${base.root.toString().replace('\\', '/')}**/*.pdf"
		globSelects(rootGlob, (base / "doc.pdf").toString()).shouldBeTrue()
	}

	test("roots a glob without a directory part in the working directory") {
		globRootAndTail("*.pdf") shouldBe ("." to "*.pdf")
	}

	test("does not split a literal path") {
		globRootAndTail("/docs/report.pdf").shouldBeNull()
	}

	test("lets a leading recursive segment match no directory at all") {
		val matcher = renewalGlobMatcher(fileSystem, "**/*.pdf")
		matcher.matches(Path("top.pdf")).shouldBeTrue()
		matcher.matches(Path("a/mid.pdf")).shouldBeTrue()
		matcher.matches(Path("a/b/deep.pdf")).shouldBeTrue()
	}

	test("keeps a single star within one directory") {
		val matcher = renewalGlobMatcher(fileSystem, "*.pdf")
		matcher.matches(Path("top.pdf")).shouldBeTrue()
		matcher.matches(Path("a/mid.pdf")).shouldBeFalse()
	}

	test("lets a recursive segment after a directory match no directory") {
		val matcher = renewalGlobMatcher(fileSystem, "a/**/b/*.pdf")
		matcher.matches(Path("a/b/direct.pdf")).shouldBeTrue()
		matcher.matches(Path("a/x/y/b/below.pdf")).shouldBeTrue()
		matcher.matches(Path("a/outside.pdf")).shouldBeFalse()
	}

	test("lets a recursive segment after a closed group or class match no directory") {
		renewalGlobMatcher(fileSystem, "{a,c}/**/x.pdf").matches(Path("a/x.pdf")).shouldBeTrue()
		renewalGlobMatcher(fileSystem, "[ac]/**/x.pdf").matches(Path("c/x.pdf")).shouldBeTrue()
	}

	test("reads a brace inside a class as a plain character") {
		renewalGlobMatcher(fileSystem, "[{]/**/x.pdf").matches(Path("{/x.pdf")).shouldBeTrue()
		renewalGlobMatcher(fileSystem, "[a{]/**/x.pdf").matches(Path("{/x.pdf")).shouldBeTrue()
	}

	test("leaves a recursive segment inside a group as the platform reads it") {
		val matcher = renewalGlobMatcher(fileSystem, "{a/**/*.pdf,b.pdf}")
		matcher.matches(Path("a/x/y.pdf")).shouldBeTrue()
		matcher.matches(Path("b.pdf")).shouldBeTrue()
		matcher.matches(Path("a/y.pdf")).shouldBeFalse()
	}

	test("leaves a double star that does not start a segment as the platform reads it") {
		val matcher = renewalGlobMatcher(fileSystem, "x**/*.pdf")
		matcher.matches(Path("xa/b.pdf")).shouldBeTrue()
		matcher.matches(Path("x.pdf")).shouldBeFalse()
	}

	test("selects the PDFs directly in the directory of a recursive glob as well as those below it") {
		globSelects("$baseSlash/**/*.pdf", "$baseSlash/top.pdf").shouldBeTrue()
		globSelects("$baseSlash/**/*.pdf", "$baseSlash/a/b/deep.pdf").shouldBeTrue()
	}

	test("reads backslashes in a wildcard glob as separators") {
		val glob = base.toString().replace('/', '\\') + "\\**\\*.pdf"
		globSelects(glob, "$base/a/report.pdf").shouldBeTrue()
	}

	test("does not select a file outside the glob's directory") {
		globSelects("$baseSlash/sub/**/*.pdf", "$baseSlash/other/report.pdf").shouldBeFalse()
	}

	test("does not select a path that leaves the glob's directory through a parent reference") {
		globSelects("$baseSlash/sub/**/*.pdf", "$baseSlash/sub/../outside.pdf").shouldBeFalse()
	}

	test("resolves parent references in the glob's directory") {
		globSelects("$baseSlash/sub/../*.pdf", "$baseSlash/report.pdf").shouldBeTrue()
	}

	test("selects only PDFs, whatever the case of their extension") {
		globSelects("$baseSlash/*", "$baseSlash/SCAN.PDF").shouldBeTrue()
		globSelects("$baseSlash/*", "$baseSlash/notes.txt").shouldBeFalse()
	}

	test("selects the file a literal glob names and no other") {
		globSelects("$baseSlash/report.pdf", "$baseSlash/report.pdf").shouldBeTrue()
		globSelects("$baseSlash/report.pdf", "$baseSlash/sub/../report.pdf").shouldBeTrue()
		globSelects("$baseSlash/sub/../report.pdf", "$baseSlash/report.pdf").shouldBeTrue()
		globSelects("$baseSlash/report.pdf", "$baseSlash/other.pdf").shouldBeFalse()
		globSelects("$baseSlash/a/report.pdf", "$baseSlash/b/report.pdf").shouldBeFalse()
	}

	test("finds the directory a glob is rooted in, and a literal glob's file, as the file system does") {
		val file = ((base / "CaseFolder").createDirectories() / "report.pdf").createFile()
		globSelects("$baseSlash/casefolder/*.pdf", file.toString()) shouldBe ignoresCase
		globSelects("$baseSlash/casefolder/report.pdf", file.toString()) shouldBe ignoresCase
		globSelects("$baseSlash/CaseFolder/REPORT.pdf", file.toString()) shouldBe ignoresCase
	}

	test("compares the path the matcher reads under the platform's letter case rules") {
		globSelects("$baseSlash/docs/report-*.pdf", "$baseSlash/docs/REPORT-1.pdf") shouldBe isWindows
	}

	test("reads the names below a glob's directory as the file system stores them").config(enabledIf = { ignoresCase }) {
		((base / "Stored").createDirectories() / "REPORT-1.pdf").createFile()
		globSelects("$baseSlash/Stored/report-*.pdf", "$baseSlash/Stored/report-1.pdf") shouldBe isWindows
	}

	test("reads Windows short names spelled alike in both paths, or below the glob's folder, as the long names they stand for")
		.config(enabledIf = { hasShortNames }) {
			globSelects("$baseSlash/LONGFO~1/*.pdf", "$baseSlash/LONGFO~1/not-saved-yet.pdf").shouldBeTrue()
			((base / "Long Folder Name" / "Inner Folder Name").createDirectories() / "a.pdf").createFile()
			globSelects("$baseSlash/**/*Name/*.pdf", "$baseSlash/LONGFO~1/INNERF~1/a.pdf").shouldBeTrue()
		}

	test("never takes a symbolic link named like the file in another letter case for that file")
		.config(enabledIf = { canLink && !ignoresCase }) {
			val folder = (base / "with-case-link").createDirectories()
			val file = (folder / "a.pdf").createFile()
			val link = (folder / "A.pdf").createSymbolicLinkPointingTo(file)
			globSelects(link.toString().replace('\\', '/'), file.toString()).shouldBeFalse()
		}

	test("compares the paths as written where no part of them exists").config(enabledIf = { freeDrive != null }) {
		globSelects("$freeDrive:/docs/**/*.pdf", "$freeDrive:/docs/a.pdf").shouldBeTrue()
		globSelects("$freeDrive:/docs/a.pdf", "$freeDrive:/docs/a.pdf").shouldBeTrue()
	}

	test("asks the file system only about the file's path and the folder or file its glob names") {
		val asked = mutableListOf<Path>()
		val record: (Path) -> Path = { path -> path.also { asked.add(it) } }
		globSelects("$baseSlash/other/**/*.pdf", "$baseSlash/docs/a.pdf", record).shouldBeFalse()
		globSelects("$baseSlash/other/a.pdf", "$baseSlash/docs/a.pdf", record).shouldBeFalse()
		asked.shouldBeEmpty()
		globSelects("$baseSlash/DOCS/**/*.pdf", "$baseSlash/docs/a.pdf", record)
		globSelects("$baseSlash/DOCS/A.pdf", "$baseSlash/docs/a.pdf", record)
		asked shouldBe listOf(base / "DOCS", base / "docs" / "a.pdf", base / "DOCS" / "A.pdf", base / "docs" / "a.pdf")
	}

	test("decides by the file system's spelling where a glob differs from the file's path only in letter case") {
		val keepsCase: (Path) -> Path = { path -> Path(path.toString().replace("kept-case", "Kept-Case", ignoreCase = true)) }
		globSelects("$baseSlash/kept-case/**/*.pdf", "$baseSlash/KEPT-CASE/a.pdf", keepsCase).shouldBeTrue()
		globSelects("$baseSlash/kept-case/a.pdf", "$baseSlash/KEPT-CASE/a.pdf", keepsCase).shouldBeTrue()
	}

	test("matches the names below a glob's folder as the file system spells them") {
		val expandsShortName: (Path) -> Path = { path -> Path(path.toString().replace("SHORTN~1", "Short Name")) }
		globSelects("$baseSlash/**/*Name/*.pdf", "$baseSlash/SHORTN~1/a.pdf", expandsShortName).shouldBeTrue()
		globSelects("$baseSlash/SHORTN~1/*.pdf", "$baseSlash/SHORTN~1/a.pdf", expandsShortName).shouldBeTrue()
	}

	test("does not select a file the file system keeps outside the glob's folder") {
		val keepsElsewhere: (Path) -> Path = { path -> if (path.endsWith("a.pdf")) base / "elsewhere" / "a.pdf" else path }
		globSelects("$baseSlash/docs/**/*.pdf", "$baseSlash/docs/a.pdf", keepsElsewhere).shouldBeFalse()
	}

	test("selects nothing through a path the platform cannot parse, or an unparseable pattern naming no file") {
		globSelects("$baseSlash/[.pdf", "$baseSlash/[.pdf").shouldBeFalse()
		globSelects("$baseSlash/*.pdf", "$baseSlash/a\u0000.pdf").shouldBeFalse()
	}

	test("selects through a pattern it cannot parse the existing file it names as written, as a run does") {
		val file = ((base / "raw").createDirectories() / "Faktura [2024-01].pdf").createFile()
		globSelects(file.toString(), file.toString()).shouldBeTrue()
		globSelects(file.toString(), (base / "raw" / "Faktura 2.pdf").toString()).shouldBeFalse()
	}

	test("takes a file that cloud storage keeps as a placeholder for an existing file, and that of a socket not") {
		withPlaceholder("a.pdf") { globNeedsFilePattern(it.toString()).shouldBeFalse() }
		withSocketFile("a.pdf") { globNeedsFilePattern(it.toString()).shouldBeTrue() }
	}

	test("selects through a pattern it cannot parse the placeholder it names as written, and no socket") {
		withPlaceholder("a [2024-01].pdf") { globSelects(it.toString(), it.toString()).shouldBeTrue() }
		withSocketFile("a [2024-01].pdf") { globSelects(it.toString(), it.toString()).shouldBeFalse() }
	}

	test("reads a path written as a glob as that path, and roots a glob in a bracketed folder there") {
		globRootAndTail("$baseSlash/Faktura [[]2024-01].pdf").shouldBeNull()
		globRootAndTail("$baseSlash/Contracts [[]2026]/**/*.pdf") shouldBe ("$baseSlash/Contracts [2026]" to "**/*.pdf")
		globRootAndTail("$baseSlash/a [[]x]/b[[]*.pdf") shouldBe ("$baseSlash/a [x]" to "b[[]*.pdf")
	}

	test("accepts an absolute path written as a glob as absolute, whatever brackets its names hold") {
		isAbsoluteGlobRoot(literalRenewalGlob("$baseSlash/Faktura [2024-01] {x}.pdf")).shouldBeTrue()
		isAbsoluteGlobRoot(literalRenewalGlob("$baseSlash/Contracts [2026]") + "/**/*.pdf").shouldBeTrue()
		isAbsoluteGlobRoot(literalRenewalGlob("Contracts [2026]") + "/**/*.pdf").shouldBeFalse()
	}

	test("selects a file whose name holds brackets through its path written as a glob, or a glob of its folder") {
		val folder = (base / "Contracts [2026]").createDirectories()
		val file = (folder / "Faktura [2024-01] {x}.pdf").createFile()
		val lookalike = ((base / "Contracts 2").createDirectories() / "Faktura 2 x.pdf").createFile()
		globSelects(literalRenewalGlob(file.toString()), file.toString()).shouldBeTrue()
		globSelects(literalRenewalGlob(file.toString()), lookalike.toString()).shouldBeFalse()
		val folderGlob = literalRenewalGlob(folder.toString().replace('\\', '/')) + "/**/*.pdf"
		globSelects(folderGlob, file.toString()).shouldBeTrue()
		globSelects(folderGlob, lookalike.toString()).shouldBeFalse()
	}

	test("selects only the file named with a star and a question mark through its path written as a glob")
		.config(enabledIf = { !isWindows }) {
			val file = ((base / "starred").createDirectories() / "a*b?.pdf").createFile()
			val lookalike = (base / "starred" / "axbc.pdf").createFile()
			globSelects(literalRenewalGlob(file.toString()), file.toString()).shouldBeTrue()
			globSelects(literalRenewalGlob(file.toString()), lookalike.toString()).shouldBeFalse()
		}

	test("checks a path written as a glob as the path, whatever brackets its names hold") {
		val folder = (base / "checked [1]").createDirectories()
		val file = (folder / "a {b}.pdf").createFile()
		globRootExists(literalRenewalGlob(file.toString())).shouldBeTrue()
		globNeedsFilePattern(literalRenewalGlob(file.toString())).shouldBeFalse()
		globNeedsFilePattern(literalRenewalGlob(folder.toString())).shouldBeTrue()
		globRootExists(literalRenewalGlob(folder.toString()) + "/*.pdf").shouldBeTrue()
		globRootExists(literalRenewalGlob(folder.toString()) + "/report-*.pdf").shouldBeTrue()
		globRootExists(literalRenewalGlob("$baseSlash/missing [1]") + "/*.pdf").shouldBeFalse()
		globRootExists(literalRenewalGlob("$baseSlash/missing [1]/a.pdf")).shouldBeFalse()
		globNeedsFilePattern(literalRenewalGlob(folder.toString()) + "/*.pdf").shouldBeFalse()
	}

	test("writes the folders a relative glob is resolved in as a glob writes a path, whatever brackets they hold") {
		val bracketed = (base / "Docs [2026]").createDirectories()
		val written = literalRenewalGlob(bracketed.toString().replace('\\', '/'))
		absolutizeGlob("*.pdf", bracketed) shouldBe "$written/*.pdf"
		absolutizeGlob("report [[]1].pdf", bracketed) shouldBe "$written/report [[]1].pdf"
	}
})
