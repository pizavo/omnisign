package cz.pizavo.omnisign.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException

/**
 * Tests for [schedulerFailureReason], the reason `schedule uninstall` and `schedule status` give when the OS
 * scheduler fails: the exception's own message, with the reason the file system leaves out of a refused access,
 * and words of its own for an exception without a message.
 *
 * The exceptions are made here, so no test asks a real OS scheduler anything.
 */
class SchedulerFailureReasonTest : FunSpec({

	test("gives the message of the exception, without the line break some programs end theirs with") {
		val notStarted = "Cannot run program \"schtasks\": error=2, No such file or directory"

		schedulerFailureReason(IOException(notStarted)) shouldBe notStarted
		schedulerFailureReason(IllegalStateException(" The job is locked.\r\n")) shouldBe "The job is locked."
	}

	test("names the file of the job and why the file system refused it") {
		val timer = "/home/user/.config/systemd/user/omnisign-renewal.timer"

		schedulerFailureReason(AccessDeniedException(timer)) shouldBe "$timer: Permission denied"
		schedulerFailureReason(NoSuchFileException(timer)) shouldBe "$timer: No such file or directory"
		schedulerFailureReason(FileSystemException(timer, null, "Read-only file system")) shouldBe
			"$timer: Read-only file system"
	}

	test("says that no reason was given for an exception without a message or with a blank one") {
		schedulerFailureReason(IllegalStateException()) shouldBe "the OS scheduler gave no reason"
		schedulerFailureReason(IllegalStateException(" \n")) shouldBe "the OS scheduler gave no reason"
	}
})
