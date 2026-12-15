package cz.pizavo.omnisign.ui.platform

import cz.pizavo.omnisign.data.file.IncompleteWriteException
import cz.pizavo.omnisign.data.file.WriteRefusedException
import cz.pizavo.omnisign.data.file.replaceFileContents
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotStartWith
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.error_write_access_denied
import omnisign.composeapp.generated.resources.error_write_directory
import omnisign.composeapp.generated.resources.error_write_folder_gone
import omnisign.composeapp.generated.resources.error_write_link_loop
import omnisign.composeapp.generated.resources.error_write_not_folder
import omnisign.composeapp.generated.resources.error_write_part_way
import omnisign.composeapp.generated.resources.error_write_read_only
import omnisign.composeapp.generated.resources.error_write_refused
import org.jetbrains.compose.resources.getString
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.util.concurrent.Executors
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Verifies that the desktop's [writeBytesToPath] replaces a file that is there in one step, leaving nothing beside
 * it, and creates the directories a new file needs; that a write that fails leaves the file there as it was, as when
 * Windows refuses to replace a file another program holds open, or the writer a read-only file, which it says in the
 * user's language; that a write in place that fails part way says the file may now be incomplete; that the write
 * happens away from the thread that asks for it; and that [writeFailureReason] says why a write failed, in the user's
 * language where the file system gives no reason of its own and where the writer refused the write.
 *
 * The spec on a file held open runs only on Windows, which alone refuses to replace such a file, the one on a
 * read-only file only for an account other than root, which may write to any file, and the one on a write in place
 * only where `/dev/full` refuses every write.
 */
class WriteBytesToPathTest : FunSpec({

	val root = tempdir().toPath()

	val windows = System.getProperty("os.name").startsWith("Windows")

	val rootAccount = System.getProperty("user.name") == "root"

	test("replaces a file that is there, leaving nothing else beside it") {
		val dir = root.resolve("replace").createDirectories()
		val file = dir.resolve("contract.pdf").also { it.writeText("signed") }

		writeBytesToPath(file.toString(), "extended".toByteArray()).shouldBeNull()

		file.readText() shouldBe "extended"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("contract.pdf")
	}

	test("writes a new file, creating the directories it needs") {
		val file = root.resolve("new").resolve("a").resolve("b").resolve("contract.pdf")

		writeBytesToPath(file.toString(), "signed".toByteArray()).shouldBeNull()

		file.readText() shouldBe "signed"
	}

	test("leaves a file another program holds open as it was, and nothing beside it, where Windows keeps it").config(
		enabledIf = { windows },
	) {
		val dir = root.resolve("held").createDirectories()
		val file = dir.resolve("contract.pdf").also { it.writeText("signed") }

		val reason = file.toFile().inputStream().use { writeBytesToPath(file.toString(), "extended".toByteArray()) }

		reason.shouldNotBeNull()
		file.readText() shouldBe "signed"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("contract.pdf")
	}

	test("refuses a read-only file in the user's language, leaving it as it was and nothing beside it").config(
		enabledIf = { !rootAccount },
	) {
		val dir = root.resolve("read-only").createDirectories()
		val file = dir.resolve("contract.pdf").also { it.writeText("signed") }
		file.toFile().setReadOnly()
		try {
			writeBytesToPath(file.toString(), "extended".toByteArray()) shouldBe
				getString(Res.string.error_write_read_only)

			file.readText() shouldBe "signed"
			dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("contract.pdf")
		} finally {
			file.toFile().setWritable(true)
		}
	}

	test("says that a file written in place may now be incomplete when the write fails part way").config(
		enabledIf = { !rootAccount && Path("/dev/full").exists() },
	) {
		writeBytesToPath("/dev/full", "signed".toByteArray()) shouldBe
			getString(Res.string.error_write_part_way, "No space left on device")
	}

	test("writes away from the thread that asks for the write") {
		val file = root.resolve("off-thread.pdf")
		var wroteOn: String? = null
		mockkStatic(::replaceFileContents)
		try {
			every { replaceFileContents(any(), any()) } answers { wroteOn = Thread.currentThread().name }

			Executors.newSingleThreadExecutor { Thread(it, "omnisign-caller") }.asCoroutineDispatcher().use { caller ->
				withContext(caller) { writeBytesToPath(file.toString(), "signed".toByteArray()) }.shouldBeNull()
			}
		} finally {
			unmockkStatic(::replaceFileContents)
		}

		wroteOn.shouldNotBeNull() shouldNotStartWith "omnisign-caller"
	}

	test("says why a write failed, in the user's language where the file system gives no reason of its own") {
		val denied = getString(Res.string.error_write_access_denied)
		val contract = Path("contract.pdf")

		AccessDeniedException("contract.pdf").writeFailureReason() shouldBe denied
		NoSuchFileException("contracts").writeFailureReason() shouldBe getString(Res.string.error_write_folder_gone)
		FileAlreadyExistsException("contracts").writeFailureReason() shouldBe
			getString(Res.string.error_write_not_folder)
		FileSystemException("contract.pdf").writeFailureReason() shouldBe getString(Res.string.error_write_refused)
		FileSystemException(".omnisign-1f.tmp", "contract.pdf", "The file is being used by another process")
			.writeFailureReason() shouldBe "The file is being used by another process"
		IOException("No space left on device").writeFailureReason() shouldBe "No space left on device"
		IncompleteWriteException(contract, IOException("No space left on device"))
			.writeFailureReason() shouldBe getString(Res.string.error_write_part_way, "No space left on device")
		IncompleteWriteException(contract, AccessDeniedException("contract.pdf"))
			.writeFailureReason() shouldBe getString(Res.string.error_write_part_way, denied)
	}

	test("says why the writer refused a write in the user's language rather than in the writer's English") {
		val contract = Path("contract.pdf")

		WriteRefusedException(contract, WriteRefusedException.Refusal.DIRECTORY).writeFailureReason() shouldBe
			getString(Res.string.error_write_directory)
		WriteRefusedException(contract, WriteRefusedException.Refusal.READ_ONLY).writeFailureReason() shouldBe
			getString(Res.string.error_write_read_only)
		WriteRefusedException(contract, WriteRefusedException.Refusal.LINK_LOOP).writeFailureReason() shouldBe
			getString(Res.string.error_write_link_loop)
	}
})
