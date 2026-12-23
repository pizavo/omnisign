package cz.pizavo.omnisign.cli

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import kotlin.io.path.writeBytes

/**
 * Verifies that [readDocument] returns what a document holds, and that the message of the exception it throws for one
 * that cannot be read says why after the path, also where the file system's own exception names the path alone
 * ([withReason]).
 */
class DocumentReadTest : FunSpec({

	test("reads the contents of a document") {
		val document = tempdir().toPath().resolve("in.pdf").also { it.writeBytes(byteArrayOf(0, -1, 37)) }

		document.readDocument() shouldBe byteArrayOf(0, -1, 37)
	}

	test("says after the path that a document is gone") {
		val document = tempdir().toPath().resolve("gone.pdf")

		val failure = shouldThrow<FileSystemException> { document.readDocument() }

		failure.message shouldBe "$document: No such file or directory"
		failure.cause.shouldBeInstanceOf<NoSuchFileException>()
	}

	test("says after the path that the access was refused") {
		AccessDeniedException("in.pdf").withReason().message shouldBe "in.pdf: Permission denied"
	}

	test("keeps the exception whose reason the file system gives, or whose reason is not known") {
		val locked = AccessDeniedException("in.pdf", null, "The file is being used by another process")
		val unknown = FileSystemException("in.pdf")

		locked.withReason() shouldBeSameInstanceAs locked
		unknown.withReason() shouldBeSameInstanceAs unknown
	}
})
