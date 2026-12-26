package cz.pizavo.omnisign.domain.usecase

import cz.pizavo.omnisign.data.file.withJunction
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Path
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Verifies what [deleteRenewalLeftovers] deletes, and above all what it does not: a file goes only when its name, its
 * kind, its age and the document it belongs to all say that a killed renewal left it.
 *
 * Linux lets no program say when a file was made, nor macOS when it last changed, so instead of making old files, the
 * specs have the clock of the file system go on after they have made them.
 */
class RenewalLeftoversTest : FunSpec({

	val windows = System.getProperty("os.name", "").startsWith("Windows")
	val number = "1234567890123456789"
	val started = Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())

	/** A file called [name] in [directory] that was last written [written] after the specs began. */
	fun file(directory: File, name: String, written: Duration = 0.days): File = File(directory, name).apply {
		writeText("PDF")
		setLastModified((started + written).toEpochMilliseconds())
	}

	/**
	 * Delete what killed runs left in [directory] by a clock that shows [later] than when the specs began, where a job
	 * covers [documents] there. Returns the directories the time was asked for in.
	 */
	fun clean(
		directory: File,
		documents: Set<String> = setOf("doc.pdf", "other.pdf"),
		later: Duration = 30.days,
		entries: List<File> = directory.listFiles()!!.toList(),
	): List<Path> = buildList {
		deleteRenewalLeftovers(directory, documents, entries) { asked -> (started + later).also { add(asked) } }
	}

	/** The names of what [directory] holds. */
	fun namesIn(directory: File): List<String> = directory.list()!!.toList()

	/** Whether this account may make symbolic links. */
	val links = try {
		tempdir().toPath().let { it.resolve("link").createSymbolicLinkPointingTo(it.resolve("target")) }
		true
	} catch (_: IOException) {
		false
	} catch (_: UnsupportedOperationException) {
		false
	}

	test("a file with another name than a renewal gives is never deleted, however old") {
		val directory = tempdir()
		val foreign = listOf(
			"doc.pdf", "doc.pdf.bak", "doc.pdf.20260613T000000Z.bak", "~\$doc.pdf", ".doc.pdf.swp",
			"doc.pdf.backup.$number.tmp", ".doc.pdf.backup.$number", ".doc.pdf.backup.$number.tmp.pdf",
			".doc.pdf.copy.$number.tmp", ".doc.pdf.$number.tmp", ".doc.pdf.backup..tmp",
			".doc.pdf.backup.123456789012345.tmp", ".doc.pdf.backup.12345678901234567890x.tmp",
			".doc.pdf.backup.18446744073709551616.tmp", ".doc.pdf.backup.123456789012345678901.tmp",
			".doc.pdf.backup.0$number.tmp", ".doc.pdf.backup.-$number.tmp", ".doc.pdf.verify.a$number.tmp",
			".doc.pdf.probe.$number.tmp~", ".backup.$number.tmp", ".other.pdf.BACKUP.$number.tmp",
			"omnisign-123456789abcdef0.tmp", ".omnisign-.tmp", ".omnisign-1234567890a.tmp",
			".omnisign-1234567890abcdef0.tmp", ".omnisign-123456789012345g.tmp", ".omnisign-0123456789abcdef.tmp",
			".omnisign-123456789abcdef1.tmp.pdf", ".omnisign-123456789abcdef2", ".omnisign_123456789abcdef3.tmp",
		).onEach { file(directory, it) }

		clean(directory).shouldBeEmpty()

		namesIn(directory) shouldContainExactlyInAnyOrder foreign
	}

	test("a temporary file of a document the job does not cover is never deleted, nor a document itself") {
		val directory = tempdir()
		val foreign = listOf(
			".third.pdf.backup.$number.tmp", ".doc.pdf.old.verify.$number.tmp", ".xdoc.pdf.probe.$number.tmp",
			".OTHER.PDF.verify.$number.tmp", ".doc.pdf.verify.$number.tmp", ".omnisign-123456789abcdef0.tmp",
		).onEach { file(directory, it) }

		clean(directory, setOf("doc.pdf", "other.pdf", ".doc.pdf.verify.$number.tmp", ".omnisign-123456789abcdef0.tmp"))

		namesIn(directory) shouldContainExactlyInAnyOrder foreign
	}

	test("a file that a renewal may still be working with is never deleted") {
		listOf(
			0.days to 0.days, 7.days - 1.hours to 0.days, 7.days - 1.hours to (-30).days, 30.days to 30.days - 1.hours,
			30.days to 23.days, 30.days to 60.days, (-30).days to (-60).days,
		).forEach { (later, written) ->
			val directory = tempdir()
			val young = listOf("backup", "probe", "verify").map { ".doc.pdf.$it.$number.tmp" }
				.plus(".omnisign-123456789abcdef0.tmp").onEach { file(directory, it, written) }

			clean(directory, later = later) shouldContainExactly listOf(directory.toPath())

			namesIn(directory) shouldContainExactlyInAnyOrder young
		}
	}

	test("a folder with the name of a temporary file is never deleted") {
		val directory = tempdir()
		val names = listOf(".doc.pdf.backup.$number.tmp", ".omnisign-123456789abcdef0.tmp")
		names.forEach { File(directory, it).mkdirs() }

		clean(directory)

		namesIn(directory) shouldContainExactlyInAnyOrder names
	}

	test("a symbolic link with the name of a temporary file is never deleted, and neither is what it points to")
		.config(enabledIf = { links }) {
			val directory = tempdir()
			val target = file(tempdir(), "target.pdf")
			val names = listOf(".doc.pdf.backup.$number.tmp", ".omnisign-123456789abcdef0.tmp")
			names.forEach { File(directory, it).toPath().createSymbolicLinkPointingTo(target.toPath()) }

			clean(directory)

			namesIn(directory) shouldContainExactlyInAnyOrder names
			target.exists() shouldBe true
		}

	test("a junction with the name of a temporary file is never deleted, and neither is what it leads to")
		.config(enabledIf = { windows }, timeout = 60.seconds) {
			val directory = tempdir()
			val target = file(tempdir(), "target.pdf")
			val name = ".doc.pdf.backup.$number.tmp"
			withJunction(File(directory, name).toPath(), target.parentFile.toPath()) {
				clean(directory)

				namesIn(directory) shouldBe listOf(name)
				target.exists() shouldBe true
			}
		}

	test("nothing is deleted where the time of the file system cannot be told") {
		val directory = tempdir()
		val leftover = file(directory, ".omnisign-123456789abcdef0.tmp")

		deleteRenewalLeftovers(directory, setOf("doc.pdf"), listOf(leftover)) { null }
		deleteRenewalLeftovers(File(directory, "gone"), setOf("doc.pdf"), listOf(leftover))

		leftover.exists() shouldBe true
	}

	test("a file that is gone, or that cannot be deleted, stops nothing") {
		val directory = tempdir()
		val held = file(directory, ".doc.pdf.verify.$number.tmp")
		val leftover = file(directory, ".omnisign-123456789abcdef0.tmp")
		val entries = listOf(File(directory, ".doc.pdf.backup.$number.tmp"), held, leftover)

		RandomAccessFile(held, "r").use {
			clean(directory, entries = entries)
			if (windows) held.exists() shouldBe true
		}

		leftover.exists() shouldBe false
	}

	test("what a killed run left more than a week ago is deleted, and nothing beside it is touched") {
		val directory = tempdir()
		val kept = listOf("doc.pdf", "other.pdf", "doc.pdf.20260613T000000Z.bak").map { file(directory, it) } +
			file(directory, ".doc.pdf.verify.8234567890123456789.tmp", written = 1.days)
		val before = kept.map { it.lastModified() }
		listOf(
			".doc.pdf.backup.$number.tmp", ".doc.pdf.probe.18446744073709551615.tmp",
			".other.pdf.verify.1234567890123456.tmp", ".omnisign-123456789abcdef0.tmp", ".omnisign-f23456789abc.tmp",
		).forEach { file(directory, it) }

		clean(directory, later = 7.days + 1.hours) shouldContainExactly listOf(directory.toPath())

		namesIn(directory) shouldContainExactlyInAnyOrder kept.map { it.name }
		kept.map { it.readText() }.toSet() shouldBe setOf("PDF")
		kept.map { it.lastModified() } shouldBe before
	}

	test("by its own clock the file system makes no file older than it is, and keeps no file that told the time") {
		val directory = tempdir()
		val name = ".doc.pdf.backup.$number.tmp"
		file(directory, name, written = (-30).days)

		deleteRenewalLeftovers(directory, setOf("doc.pdf"), directory.listFiles()!!.toList())

		namesIn(directory) shouldBe listOf(name)
	}
})
