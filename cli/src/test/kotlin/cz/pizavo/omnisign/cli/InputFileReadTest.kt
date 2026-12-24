package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.testing.test
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import kotlin.io.path.writeBytes

/**
 * Verifies that [readInputFile] gives a command the contents of the file its user named, and ends it with status 1,
 * after a line that names the file and says why, when the file cannot be read; and that [readFailureReason] gives a
 * reason also where the file system's own exception names the path alone.
 */
class InputFileReadTest : FunSpec({

	/** A command that reads [file] and prints its bytes. */
	class Reader(private val file: String) : CliktCommand(name = "read") {
		override fun run() = echo(readInputFile(file).joinToString())
	}

	test("gives the contents of the file") {
		val file = tempdir().toPath().resolve("in.pem").also { it.writeBytes(byteArrayOf(0, -1, 37)) }

		val result = Reader(file.toString()).test("")

		result.statusCode shouldBe 0
		result.stdout shouldBe "0, -1, 37\n"
	}

	test("ends the command with status 1 after naming a file that is gone, and why it cannot be read") {
		val file = tempdir().toPath().resolve("gone.pem")

		val result = Reader(file.toString()).test("")

		result.statusCode shouldBe 1
		result.stdout shouldBe ""
		result.stderr shouldBe "❌ Cannot read file '$file': No such file or directory\n"
	}

	test("ends the command with status 1 for a name the file system cannot take") {
		val result = Reader("in\u0000.pem").test("")

		result.statusCode shouldBe 1
		result.stderr shouldStartWith "❌ Cannot read file 'in\u0000.pem': "
	}

	test("says why a file cannot be read, once without its name when the file system gives a reason") {
		readFailureReason(AccessDeniedException("in.pem")) shouldBe "Permission denied"
		readFailureReason(NoSuchFileException("in.pem")) shouldBe "No such file or directory"
		readFailureReason(FileSystemException("in.pem", null, "The cloud file provider is not running")) shouldBe
			"The cloud file provider is not running"
		readFailureReason(FileSystemException("in.pem")) shouldBe "the file system gave no reason"
		readFailureReason(IOException("Is a directory")) shouldBe "Is a directory"
		readFailureReason(IOException()) shouldBe "an input or output error occurred"
	}
})
