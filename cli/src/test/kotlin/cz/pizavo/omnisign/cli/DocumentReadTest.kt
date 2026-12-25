package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.testing.test
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.writeBytes

/**
 * Verifies that [readDocument] gives a command what a document holds, and ends it with status 1, after naming the
 * document and saying why, when it cannot be read: on stderr, or as the command's JSON result with `--json`. The
 * reason is given also where the file system's own exception names the path alone ([withReason]).
 */
class DocumentReadTest : FunSpec({

	/** A command that reads [document] and prints its bytes, or with [json] the error between angle brackets. */
	class Reader(private val document: Path, private val json: Boolean) : CliktCommand(name = "read") {
		override fun run() = echo(readDocument(document, json) { "<${it.message}>" }.joinToString())
	}

	test("gives the contents of a document") {
		val document = tempdir().toPath().resolve("in.pdf").also { it.writeBytes(byteArrayOf(0, -1, 37)) }

		val result = Reader(document, json = false).test("")

		result.statusCode shouldBe 0
		result.stdout shouldBe "0, -1, 37\n"
	}

	test("ends the command with status 1 after naming a document that is gone, and why it cannot be read") {
		val document = tempdir().toPath().resolve("gone.pdf")

		val text = Reader(document, json = false).test("")
		val json = Reader(document, json = true).test("")

		text.statusCode shouldBe 1
		text.stdout shouldBe ""
		text.stderr shouldBe "❌ Cannot read file '$document': No such file or directory\n"
		json.statusCode shouldBe 1
		json.stdout shouldBe "<Cannot read file '$document': No such file or directory>\n"
		json.stderr shouldBe ""
	}

	test("gives a missing file and a refused access a reason after the path, and keeps the exception as the cause") {
		val gone = NoSuchFileException("in.pdf")

		gone.withReason().message shouldBe "in.pdf: No such file or directory"
		gone.withReason().cause shouldBeSameInstanceAs gone
		AccessDeniedException("in.pdf").withReason().message shouldBe "in.pdf: Permission denied"
	}

	test("keeps the exception whose reason the file system gives, or whose reason is not known") {
		val locked = AccessDeniedException("in.pdf", null, "The file is being used by another process")
		val unknown = FileSystemException("in.pdf")

		locked.withReason() shouldBeSameInstanceAs locked
		unknown.withReason() shouldBeSameInstanceAs unknown
	}
})
