package cz.pizavo.omnisign.ui.platform

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.ranges.shouldBeIn
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import java.io.ByteArrayInputStream
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeText
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that [supportLogArchive] puts the newest logs into a support archive, as many as fit in its budget, that it
 * cuts a plain log that does not fit to its last lines that do, while it leaves out a rolled, compressed one and every
 * log older than one that did not fit, and that `diagnostics.txt` says after the header which logs the archive holds,
 * which it cut and which it left out; and that the export behind the Help panel's Export logs
 * ([exportSupportLogArchive]) asks for a destination first, suggesting a name stamped with the time, builds no archive
 * when none is chosen and builds one away from the thread that asked, and reports a logs folder it cannot read.
 */
class SupportLogArchiveTest : FunSpec({

	val header = "OmniSign support diagnostics\nApp version: test\n"

	val now = 1_765_500_000_000L

	/**
	 * Write [text] to the log [name] in [dir], last modified [minutesAgo] minutes before [now].
	 */
	fun log(dir: Path, name: String, text: String, minutesAgo: Long): Path = dir.resolve(name).also {
		it.writeText(text)
		it.setLastModifiedTime(FileTime.fromMillis(now - minutesAgo * 60_000))
	}

	/**
	 * The entries of the zip [archive] with their text, in the order the archive holds them.
	 */
	fun entries(archive: ByteArray): Map<String, String> = ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
		generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes().decodeToString() }
	}

	test("holds every log that fits, newest first, after diagnostics that open with the header and list them") {
		val dir = tempdir().toPath()
		log(dir, "omnisign.log", "today\n", 0)
		log(dir, "omnisign.2026-12-10.log.gz", "two days ago", 2 * 1440)
		log(dir, "omnisign.2026-12-11.log.gz", "yesterday", 1440)
		dir.resolve("notes.txt").writeText("not a log")
		dir.resolve("archived.log").createDirectories()

		val archive = entries(supportLogArchive(dir, header, budget = 1000))

		archive.keys.toList() shouldContainExactly
			listOf("diagnostics.txt", "omnisign.log", "omnisign.2026-12-11.log.gz", "omnisign.2026-12-10.log.gz")
		archive["diagnostics.txt"] shouldBe header +
			"Logs, newest first, at most 1000 bytes of them: omnisign.log, omnisign.2026-12-11.log.gz, " +
			"omnisign.2026-12-10.log.gz\n"
		archive["omnisign.log"] shouldBe "today\n"
		archive["omnisign.2026-12-11.log.gz"] shouldBe "yesterday"
		archive["omnisign.2026-12-10.log.gz"] shouldBe "two days ago"
	}

	test("leaves out a rolled log that does not fit, and every log older than it, even one that would fit") {
		val dir = tempdir().toPath()
		log(dir, "omnisign.log", "a".repeat(40), 0)
		log(dir, "omnisign.2026-12-11.log.gz", "b".repeat(40), 1440)
		log(dir, "omnisign.2026-12-10.log.gz", "c".repeat(50), 2 * 1440)
		log(dir, "omnisign.2026-12-09.log.gz", "d".repeat(10), 3 * 1440)

		val archive = entries(supportLogArchive(dir, header, budget = 100))

		archive.keys.toList() shouldContainExactly
			listOf("diagnostics.txt", "omnisign.log", "omnisign.2026-12-11.log.gz")
		archive["diagnostics.txt"] shouldBe header +
			"Logs, newest first, at most 100 bytes of them: omnisign.log, omnisign.2026-12-11.log.gz\n" +
			"Left out, being older: omnisign.2026-12-10.log.gz, omnisign.2026-12-09.log.gz\n"
	}

	test("cuts a current log larger than the budget to its last lines that fit, and leaves out the older logs") {
		val dir = tempdir().toPath()
		log(dir, "omnisign.log", (1..10).joinToString("") { "line " + "$it".padStart(4, '0') + "\n" }, 0)
		log(dir, "omnisign.2026-12-11.log.gz", "yesterday", 1440)

		val archive = entries(supportLogArchive(dir, header, budget = 35))

		archive.keys.toList() shouldContainExactly listOf("diagnostics.txt", "omnisign.log")
		archive["omnisign.log"] shouldBe "line 0008\nline 0009\nline 0010\n"
		archive["diagnostics.txt"] shouldBe header +
			"Logs, newest first, at most 35 bytes of them: none\n" +
			"Cut to its last lines: omnisign.log\n" +
			"Left out, being older: omnisign.2026-12-11.log.gz\n"
	}

	test("cuts a plain log to what is left after the newer logs, and leaves it out when nothing is left") {
		val dir = tempdir().toPath()
		log(dir, "omnisign.log", "a".repeat(30), 0)
		log(dir, "omnisign.old.log", "first\nsecond\nthird\n", 1440)
		val spent = tempdir().toPath()
		log(spent, "omnisign.log", "a".repeat(30), 0)
		log(spent, "omnisign.old.log", "first\n", 1440)

		val cut = entries(supportLogArchive(dir, header, budget = 45))
		val leftOut = entries(supportLogArchive(spent, header, budget = 30))

		cut["omnisign.old.log"] shouldBe "second\nthird\n"
		cut["diagnostics.txt"] shouldBe header +
			"Logs, newest first, at most 45 bytes of them: omnisign.log\nCut to its last lines: omnisign.old.log\n"
		leftOut.keys.toList() shouldContainExactly listOf("diagnostics.txt", "omnisign.log")
		leftOut["diagnostics.txt"] shouldBe header +
			"Logs, newest first, at most 30 bytes of them: omnisign.log\nLeft out, being older: omnisign.old.log\n"
	}

	test("keeps the cut bytes as they are when no line starts among them") {
		val unbroken = tempdir().toPath().also { log(it, "omnisign.log", "x".repeat(100), 0) }
		val endedOnce = tempdir().toPath().also { log(it, "omnisign.log", "y".repeat(50) + "\n", 0) }

		entries(supportLogArchive(unbroken, header, budget = 30))["omnisign.log"] shouldBe "x".repeat(30)
		entries(supportLogArchive(endedOnce, header, budget = 20))["omnisign.log"] shouldBe "y".repeat(19) + "\n"
	}

	test("keeps a line that starts right where the cut falls, and leaves out the end of a line cut before it") {
		val dir = tempdir().toPath().also { log(it, "omnisign.log", "aaaa\nbbbb\ncccc\n", 0) }

		entries(supportLogArchive(dir, header, budget = 10))["omnisign.log"] shouldBe "bbbb\ncccc\n"
		entries(supportLogArchive(dir, header, budget = 11))["omnisign.log"] shouldBe "bbbb\ncccc\n"
		entries(supportLogArchive(dir, header, budget = 12))["omnisign.log"] shouldBe "bbbb\ncccc\n"
	}

	test("orders logs as old as each other by name, the later name first") {
		val dir = tempdir().toPath()
		log(dir, "omnisign.2026-12-09.log.gz", "older", 1440)
		log(dir, "omnisign.2026-12-10.log.gz", "newer", 1440)

		entries(supportLogArchive(dir, header, budget = 1000)).keys.toList() shouldContainExactly
			listOf("diagnostics.txt", "omnisign.2026-12-10.log.gz", "omnisign.2026-12-09.log.gz")
	}

	test("asks for a destination first, suggesting a name stamped with the time, and writes the archive there") {
		val dir = tempdir().toPath().also { log(it, "omnisign.log", "today\n", 0) }
		val target = tempdir().toPath().resolve("support/omnisign-logs.zip")
		var suggested: String? = null
		val started = Clock.System.now()

		val outcome = exportSupportLogArchive(dir, { header }) { name ->
			suggested = name
			target.toString()
		}

		outcome shouldBe SaveOutcome.Saved(target.toString())
		val stamp = Regex("""omnisign-logs-(\d{4})(\d\d)(\d\d)-(\d\d)(\d\d)(\d\d)""")
			.matchEntire(suggested.shouldNotBeNull()).shouldNotBeNull().groupValues.drop(1).map { it.toInt() }
		LocalDateTime(stamp[0], stamp[1], stamp[2], stamp[3], stamp[4], stamp[5])
			.toInstant(TimeZone.currentSystemDefault()) shouldBeIn started - 1.seconds..Clock.System.now()
		entries(target.readBytes()).keys.toList() shouldContainExactly listOf("diagnostics.txt", "omnisign.log")
	}

	test("builds no archive when no destination is chosen") {
		val dir = tempdir().toPath().also { log(it, "omnisign.log", "today\n", 0) }

		exportSupportLogArchive(dir, { error("No archive is to be built") }) { null } shouldBe SaveOutcome.Cancelled
	}

	test("builds the archive away from the thread that asked for the export") {
		val dir = tempdir().toPath().also { log(it, "omnisign.log", "today\n", 0) }
		val target = tempdir().toPath().resolve("omnisign-logs.zip")
		var builtOn: String? = null

		Executors.newSingleThreadExecutor { Thread(it, "omnisign-ui") }.asCoroutineDispatcher().use { ui ->
			withContext(ui) {
				exportSupportLogArchive(dir, {
					builtOn = Thread.currentThread().name
					header
				}) { target.toString() }
			} shouldBe SaveOutcome.Saved(target.toString())
		}

		builtOn.shouldNotBeNull() shouldNotStartWith "omnisign-ui"
	}

	test("reports a logs folder it cannot read as a failure, writing nothing") {
		val missing = tempdir().toPath().resolve("gone")
		val target = tempdir().toPath().resolve("omnisign-logs.zip")

		exportSupportLogArchive(missing, { header }) { target.toString() }.shouldBeInstanceOf<SaveOutcome.Failed>()

		target.exists() shouldBe false
	}
})
