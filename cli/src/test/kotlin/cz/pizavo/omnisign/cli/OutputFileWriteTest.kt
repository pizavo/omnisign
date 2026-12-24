package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.cli.json.JsonError
import cz.pizavo.omnisign.data.file.IncompleteWriteException
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * Verifies that [failureReason] and [whatWasLeft] say why a command could not write its result and what became of
 * the file it was to write, in the words of the file system where it gives a reason, as [writeOutputFile] reports
 * them, and that [writeFailure] makes of both the error that names the file.
 */
class OutputFileWriteTest : FunSpec({

	test("says why a write failed, in the words of the file system when it gives a reason") {
		FileSystemException("x", "y", "The file is being used by another process").failureReason() shouldBe
			"The file is being used by another process"
		AccessDeniedException("x").failureReason() shouldBe
			"access was denied: the account may not write there, or a program has it open"
		NoSuchFileException("missing-drive").failureReason() shouldBe "missing-drive does not exist"
		FileAlreadyExistsException("blocker").failureReason() shouldBe "blocker is not a directory"
		FileSystemException("x").failureReason() shouldBe "the file system refused to change x"
		IOException("No space left on device").failureReason() shouldBe "No space left on device"
		IOException().failureReason() shouldBe "an input or output error occurred"
		IncompleteWriteException(Path.of("out.pdf"), AccessDeniedException("out.pdf")).failureReason() shouldBe
			"access was denied: the account may not write there, or a program has it open"
	}

	test("says that a file was left as it was, unless a write in place failed part way") {
		IOException("No space left on device").whatWasLeft() shouldBe
			"Nothing was written there, and a file that was there is unchanged."
		IncompleteWriteException(Path.of("out.pdf"), IOException("No space left on device")).whatWasLeft() shouldBe
			"It was being written in place, so what is there now may be incomplete."
	}

	test("reports a failed write with the file, why it failed and what became of the file") {
		IOException("No space left on device").writeFailure(Path.of("out.xml")) shouldBe JsonError(
			message = "Could not write out.xml: No space left on device",
			details = "Nothing was written there, and a file that was there is unchanged.",
		)
	}
})
