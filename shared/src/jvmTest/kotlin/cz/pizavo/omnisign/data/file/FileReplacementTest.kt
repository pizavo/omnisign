package cz.pizavo.omnisign.data.file

import cz.pizavo.omnisign.data.denyReading
import cz.pizavo.omnisign.data.util.kernel32Function
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributeView
import java.nio.file.attribute.DosFileAttributes
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.createLinkPointingTo
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileAttributesView
import kotlin.io.path.fileStore
import kotlin.io.path.getAttribute
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readAttributes
import kotlin.io.path.readBytes
import kotlin.io.path.readSymbolicLink
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

/**
 * Verifies that [replaceFileContents] writes a document in one step, as it must when the document replaces the
 * only copy of a signed one: a failure leaves the file there as it was and nothing beside it, and a success leaves
 * the file with the permissions and links a write in place would. Where no new file can stand in for
 * the old one, it verifies that the file is written in place instead: a device, a file with other names, a file in
 * a directory where no new file can be made, a file with an access control list of its own, and a file Windows
 * compresses where a new file beside it would not be, or the other way round; that the file of a Unix domain socket,
 * which no write can open, is left as it was; and that a file Windows keeps as a reparse point holding data, as cloud
 * storage keeps its placeholders, is replaced as a regular file is, while a link or special file it keeps so is not.
 * On Windows, it verifies that the mark of a file from the internet stays on the file, without any other stream.
 * Given the contents a file is expected to hold, it verifies that the file is replaced, or written in place, only
 * while it holds them, and that one another program saved since, one that is gone, one that cannot be read and a
 * device are left as they are.
 *
 * The specs that need symbolic links run only where the system lets them make one, which Windows allows only with
 * a privilege, those on permissions only on a file system with POSIX permissions, the one on a group only where
 * the account belongs to a group besides that of its new files, the one on a named pipe only where `mkfifo` makes
 * one, those on access control lists, DOS flags and alternate data streams only on a file system with them, as Windows
 * has, and the one on compression only where Windows compresses files.
 */
class FileReplacementTest : FunSpec({

	val root = tempdir().toPath()

	val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()

	val acl = "acl" in FileSystems.getDefault().supportedFileAttributeViews()

	val windows = System.getProperty("os.name").startsWith("Windows")

	val dos = !posix && root.fileStore().supportsFileAttributeView(DosFileAttributeView::class.java)

	val streams = dos && root.fileStore().supportsFileAttributeView(UserDefinedFileAttributeView::class.java)

	/** The alternate data streams of this file, each name with what the stream holds. */
	fun Path.streams(): Map<String, String> {
		val view = fileAttributesView<UserDefinedFileAttributeView>()
		return view.list().associateWith { name ->
			ByteBuffer.allocate(view.size(name)).also { view.read(name, it) }.array().decodeToString()
		}
	}

	/** Have this file hold [contents] in the alternate data stream called [name]. */
	fun Path.writeStream(name: String, contents: String) {
		fileAttributesView<UserDefinedFileAttributeView>().write(name, ByteBuffer.wrap(contents.toByteArray()))
	}

	/**
	 * Have Windows compress the file or folder at [path], as Explorer's "Compress contents to save disk space" does,
	 * through `DeviceIoControl` with `FSCTL_SET_COMPRESSION`. A compressed folder compresses the files made in it from
	 * then on, and leaves those it holds as they were.
	 *
	 * @return Whether Windows compressed it, which it does only on a file system with compression, as NTFS.
	 */
	fun compress(path: Path): Boolean = Arena.ofConfined().use { arena ->
		val createFile = kernel32Function(
			"CreateFileW",
			FunctionDescriptor.of(
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
			),
		)
		val deviceIoControl = kernel32Function(
			"DeviceIoControl",
			FunctionDescriptor.of(
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.JAVA_INT,
				ValueLayout.ADDRESS,
				ValueLayout.ADDRESS,
			),
		)
		val closeHandle = kernel32Function(
			"CloseHandle",
			FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
		)
		val handle = createFile.invokeExact(
			arena.allocateFrom(path.toAbsolutePath().toString(), StandardCharsets.UTF_16LE),
			0xC0000000.toInt(),
			7,
			MemorySegment.NULL,
			3,
			if (path.isDirectory()) 0x02000000 else 0,
			MemorySegment.NULL,
		) as MemorySegment
		if (handle.address() == -1L) return@use false
		try {
			val format = arena.allocate(ValueLayout.JAVA_SHORT).also { it.set(ValueLayout.JAVA_SHORT, 0, 1.toShort()) }
			val returned = arena.allocate(ValueLayout.JAVA_INT)
			deviceIoControl.invokeExact(
				handle,
				0x9C040,
				format,
				2,
				MemorySegment.NULL,
				0,
				returned,
				MemorySegment.NULL,
			) as Int != 0
		} finally {
			closeHandle.invokeExact(handle) as Int
		}
	}

	val compression = windows && compress(root.resolve("probe-compression").also { it.writeText("probe") })

	val links = try {
		root.resolve("probe-link").createSymbolicLinkPointingTo(root.resolve("probe-target"))
		true
	} catch (_: IOException) {
		false
	} catch (_: UnsupportedOperationException) {
		false
	}

	val pipes = !windows && Path.of("/usr/bin/mkfifo").exists()

	val otherGroup: GroupPrincipal? = if (!posix) {
		null
	} else {
		val probe = root.resolve("probe-group").also { it.writeText("probe") }
		val view = probe.fileAttributesView<PosixFileAttributeView>()
		val own = view.readAttributes().group()
		val lookup = probe.fileSystem.userPrincipalLookupService
		val names = runCatching {
			ProcessBuilder("id", "-Gn").start().inputStream.bufferedReader().use { it.readText() }
		}.getOrDefault("")
		names.trim().split(Regex("\\s+")).asSequence()
			.mapNotNull { name -> runCatching { lookup.lookupPrincipalByGroupName(name) }.getOrNull() }
			.firstOrNull { group -> group != own && runCatching { view.setGroup(group) }.isSuccess }
	}

	/** Make a new, empty directory named [name] for one test. */
	fun directory(name: String): Path = root.resolve(name).createDirectories()

	/**
	 * Keep this account from making new files in [dir], by its POSIX permissions or, on Windows, by an access control
	 * entry that denies it, until what this returns is closed.
	 */
	fun denyNewFiles(dir: Path): AutoCloseable {
		if (posix) {
			val permissions = dir.getPosixFilePermissions()
			dir.setPosixFilePermissions(PosixFilePermissions.fromString("r-xr-xr-x"))
			return AutoCloseable { dir.setPosixFilePermissions(permissions) }
		}
		val view = dir.fileAttributesView<AclFileAttributeView>()
		val entries = view.acl
		val account = dir.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
		view.acl = listOf(
			AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(account)
				.setPermissions(AclEntryPermission.ADD_FILE).build(),
		) + entries
		return AutoCloseable { view.acl = entries }
	}

	test("writes a new file, creating the directories it needs") {
		val file = directory("new").resolve("a/b/out.pdf")

		replaceFileContents(file, "signed".toByteArray())

		file.readText() shouldBe "signed"
	}

	test("replaces a file, leaving nothing else beside it") {
		val dir = directory("replace")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }

		replaceFileContents(file, "extended".toByteArray())

		file.readText() shouldBe "extended"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("leaves a file as it was, and nothing beside it, when the new contents cannot be moved over it") {
		val dir = directory("refused")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }

		shouldThrow<FileSystemException> {
			replaceFileContents(file, "extended".toByteArray()) { _, target ->
				throw FileSystemException("$target", null, "it is in use")
			}
		}.reason shouldBe "it is in use"

		file.readText() shouldBe "original"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("leaves nothing behind when the contents of a new file cannot be moved into place") {
		val dir = directory("refused-new")

		shouldThrow<FileSystemException> {
			replaceFileContents(dir.resolve("out.pdf"), "signed".toByteArray()) { _, target ->
				throw FileSystemException("$target", null, "it is in use")
			}
		}

		dir.listDirectoryEntries().shouldBeEmpty()
	}

	test("replaces a file whose name is as long as a name may be") {
		val dir = directory("long-name")
		val file = dir.resolve("a".repeat(250) + ".pdf").also { it.writeText("original") }

		replaceFileContents(file, "extended".toByteArray())

		file.readText() shouldBe "extended"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf(file.name)
	}

	test("writes a file with other names (hard links) in place, so that they all name the new contents") {
		val dir = directory("hard-links")
		listOf("out.pdf", "b".repeat(250) + ".pdf").forEachIndexed { index, name ->
			val file = dir.resolve(name).also { it.writeText("original") }
			val link = dir.resolve("link-$index.pdf").createLinkPointingTo(file)

			replaceFileContents(file, "extended".toByteArray())

			link.readText() shouldBe "extended"
		}
		dir.listDirectoryEntries().size shouldBe 4
	}

	test("writes a file in place in a directory where no new file can be made").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = directory("no-new-files")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }

		denyNewFiles(dir).use { replaceFileContents(file, "extended".toByteArray()) }

		file.readText() shouldBe "extended"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("refuses a new file in a directory where no new file can be made, making nothing there").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = directory("no-new-file")

		denyNewFiles(dir).use {
			shouldThrow<AccessDeniedException> { replaceFileContents(dir.resolve("out.pdf"), "signed".toByteArray()) }
		}

		dir.listDirectoryEntries().shouldBeEmpty()
	}

	test("writes a file in place whose access control list a new file would not have").config(enabledIf = { acl }) {
		val file = directory("acl").resolve("out.pdf").also { it.writeText("original") }
		val view = file.fileAttributesView<AclFileAttributeView>()
		val account = file.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
		val entries = view.acl + AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(account)
			.setPermissions(AclEntryPermission.READ_DATA).build()
		view.acl = entries

		replaceFileContents(file, "extended".toByteArray())

		file.readText() shouldBe "extended"
		view.acl shouldBe entries
		file.parent.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("writes a file Windows compresses in place, where a new file would not be, so that it stays so").config(
		enabledIf = { compression },
	) {
		val dir = directory("compressed")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }
		compress(file) shouldBe true
		var moved = false

		replaceFileContents(file, "extended".toByteArray()) { _, _ -> moved = true }

		moved shouldBe false
		file.readText() shouldBe "extended"
		(file.getAttribute("dos:attributes") as Int and 0x800) shouldBe 0x800
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("writes a file in place that a folder compressed since would compress, so that it stays uncompressed").config(
		enabledIf = { compression },
	) {
		val dir = directory("compressed-since")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }
		compress(dir) shouldBe true
		var moved = false

		replaceFileContents(file, "extended".toByteArray()) { _, _ -> moved = true }

		moved shouldBe false
		file.readText() shouldBe "extended"
		(file.getAttribute("dos:attributes") as Int and 0x800) shouldBe 0
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("replaces a file that a compressed folder compressed, so that it stays compressed").config(
		enabledIf = { compression },
	) {
		val dir = directory("compressed-folder").also { compress(it) shouldBe true }
		val file = dir.resolve("out.pdf").also { it.writeText("original") }
		var moved = false

		replaceFileContents(file, "extended".toByteArray()) { replacement, target ->
			moved = true
			replacement.moveTo(target, StandardCopyOption.REPLACE_EXISTING)
		}

		moved shouldBe true
		file.readText() shouldBe "extended"
		(file.getAttribute("dos:attributes") as Int and 0x800) shouldBe 0x800
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("tells files apart by whether Windows compresses or encrypts them, whatever else their attributes say") {
		val compressed = 0x800
		val encrypted = 0x4000
		val others = 0x2027

		sameCompressionAndEncryption(0, 0) shouldBe true
		sameCompressionAndEncryption(others, 0) shouldBe true
		sameCompressionAndEncryption(compressed, compressed or others) shouldBe true
		sameCompressionAndEncryption(encrypted, encrypted) shouldBe true
		sameCompressionAndEncryption(compressed or encrypted, compressed or encrypted) shouldBe true
		sameCompressionAndEncryption(compressed, 0) shouldBe false
		sameCompressionAndEncryption(0, compressed) shouldBe false
		sameCompressionAndEncryption(encrypted, 0) shouldBe false
		sameCompressionAndEncryption(0, encrypted or others) shouldBe false
		sameCompressionAndEncryption(compressed, encrypted) shouldBe false
	}

	test("writes into a device in place, leaving it a device, as NUL on Windows and /dev/null elsewhere").config(
		enabledIf = { windows || (System.getProperty("user.name") != "root" && Path.of("/dev/null").exists()) },
	) {
		val dir = directory("device")
		val device = if (windows) dir.resolve("NUL") else Path.of("/dev/null")

		replaceFileContents(device, "signed".toByteArray())

		device.isRegularFile() shouldBe false
		dir.listDirectoryEntries().shouldBeEmpty()
	}

	test("writes into a named pipe in place, which stays a pipe").config(enabledIf = { pipes }) {
		val dir = directory("pipe")
		val pipe = dir.resolve("out.pdf")
		ProcessBuilder("mkfifo", pipe.toString()).start().waitFor() shouldBe 0
		val received = CompletableFuture.supplyAsync { pipe.readBytes() }

		replaceFileContents(pipe, "signed".toByteArray())

		received.get(10, TimeUnit.SECONDS).decodeToString() shouldBe "signed"
		pipe.readAttributes<BasicFileAttributes>().isOther shouldBe true
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("leaves the file of a Unix domain socket as it was, which no write can open, and nothing beside it") {
		val dir = createTempDirectory("os")
		val socket = dir.resolve("out.pdf")
		try {
			ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
				server.bind(UnixDomainSocketAddress.of(socket))

				shouldThrow<FileSystemException> { replaceFileContents(socket, "signed".toByteArray()) }

				socket.readAttributes<BasicFileAttributes>().isOther shouldBe true
				dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
			}
		} finally {
			socket.deleteIfExists()
			dir.deleteIfExists()
		}
	}

	test("writes in place a file that is not a regular one, unless Windows keeps it as a reparse point holding data") {
		val regular = mockk<BasicFileAttributes> { every { isRegularFile } returns true }
		val other = mockk<BasicFileAttributes> { every { isRegularFile } returns false }
		val cloudPlaceholder = 0x9000601A.toInt()
		val deduplicated = 0x80000013.toInt()
		val socket = 0x80000023.toInt()
		val wslLink = 0xA000001D.toInt()

		regular.isWrittenInPlace { error("A regular file has no reparse tag to read") } shouldBe false
		other.isWrittenInPlace { null } shouldBe true
		other.isWrittenInPlace { cloudPlaceholder } shouldBe false
		other.isWrittenInPlace { deduplicated } shouldBe false
		other.isWrittenInPlace { socket } shouldBe true
		other.isWrittenInPlace { wslLink } shouldBe true
	}

	test("says that a write in place which failed part way may have left the file incomplete").config(
		enabledIf = { System.getProperty("user.name") != "root" && Path.of("/dev/full").exists() },
	) {
		val failure = shouldThrow<IncompleteWriteException> {
			replaceFileContents(Path.of("/dev/full"), "signed".toByteArray())
		}

		failure.failure.message shouldBe "No space left on device"
	}

	test("leaves a directory in the file's place as it was, and nothing it wrote beside it") {
		val dir = directory("in-the-way")
		val blocked = dir.resolve("out.pdf").createDirectories()
		blocked.resolve("keep.txt").writeText("kept")

		val refused = shouldThrow<WriteRefusedException> { replaceFileContents(blocked, "signed".toByteArray()) }
		refused.refusal shouldBe WriteRefusedException.Refusal.DIRECTORY
		refused.reason shouldBe "it is a directory"

		blocked.resolve("keep.txt").readText() shouldBe "kept"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("refuses a file that cannot be written to, leaving it as it was").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = directory("read-only")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }
		file.toFile().setReadOnly()
		try {
			val refused = shouldThrow<WriteRefusedException> { replaceFileContents(file, "signed".toByteArray()) }
			refused.refusal shouldBe WriteRefusedException.Refusal.READ_ONLY
			refused.reason shouldBe "it is read-only"

			file.readText() shouldBe "original"
			dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
		} finally {
			file.toFile().setWritable(true)
		}
	}

	test("keeps the POSIX permissions of the file it replaces").config(enabledIf = { posix }) {
		val file = directory("permissions").resolve("out.pdf").also { it.writeText("original") }
		file.setPosixFilePermissions(PosixFilePermissions.fromString("rw-r-----"))

		replaceFileContents(file, "extended".toByteArray())

		PosixFilePermissions.toString(file.getPosixFilePermissions()) shouldBe "rw-r-----"
	}

	test("starts a file that is to replace another readable by its owner alone, where there are POSIX permissions") {
		val ownerOnly = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
		val zip = mapOf("create" to "true", "enablePosixFileAttributes" to "true", "defaultPermissions" to "rw-r--r--")
		FileSystems.newFileSystem(directory("start").resolve("posix.zip"), zip).use { zipped ->
			val replaced = zipped.getPath("/out.pdf").also { it.writeText("original") }

			val replacement = requireNotNull(replaced.newReplacement(replacing = true))
			val fresh = requireNotNull(zipped.getPath("/new.pdf").newReplacement(replacing = false))

			replacement.getPosixFilePermissions() shouldBe ownerOnly
			PosixFilePermissions.toString(fresh.getPosixFilePermissions()) shouldBe "rw-r--r--"
		}
	}

	test("starts the file that is to replace another readable by its owner alone").config(enabledIf = { posix }) {
		val file = directory("start-posix").resolve("out.pdf").also { it.writeText("original") }
		file.setPosixFilePermissions(PosixFilePermissions.fromString("rw-r--r--"))

		val replacement = requireNotNull(file.newReplacement(replacing = true))

		PosixFilePermissions.toString(replacement.getPosixFilePermissions()) shouldBe "rw-------"
	}

	test("keeps the group of the file it replaces").config(enabledIf = { otherGroup != null }) {
		val group = requireNotNull(otherGroup)
		val file = directory("group").resolve("out.pdf").also { it.writeText("original") }
		file.fileAttributesView<PosixFileAttributeView>().setGroup(group)

		replaceFileContents(file, "extended".toByteArray())

		file.readText() shouldBe "extended"
		file.fileAttributesView<PosixFileAttributeView>().readAttributes().group() shouldBe group
	}

	test("keeps the hidden and system flags of the file it replaces, each as it was").config(enabledIf = { dos }) {
		listOf(false to false, true to false, false to true, true to true).forEach { (hidden, system) ->
			withClue("hidden $hidden, system $system") {
				val file = directory("flags-$hidden-$system").resolve("out.pdf").also { it.writeText("original") }
				val flags = file.fileAttributesView<DosFileAttributeView>()
				flags.setHidden(hidden)
				flags.setSystem(system)
				var replacedWith: Pair<Boolean, Boolean>? = null

				replaceFileContents(file, "extended".toByteArray()) { replacement, target ->
					val attributes = replacement.readAttributes<DosFileAttributes>()
					replacedWith = attributes.isHidden to attributes.isSystem
					replacement.moveTo(target, StandardCopyOption.REPLACE_EXISTING)
				}

				replacedWith shouldBe (hidden to system)
				file.readText() shouldBe "extended"
				file.readAttributes<DosFileAttributes>().let { it.isHidden to it.isSystem } shouldBe (hidden to system)
				file.parent.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
			}
		}
	}

	test("keeps the mark of a file from the internet, byte for byte, and none of its other streams").config(
		enabledIf = { streams },
	) {
		val mark = "[ZoneTransfer]\r\nZoneId=3\r\nHostUrl=https://example.com/smlouva-č.pdf\r\n"
		listOf(false, true).forEach { hidden ->
			withClue("hidden $hidden") {
				val file = directory("zone-$hidden").resolve("out.pdf").also { it.writeText("original") }
				file.writeStream("Zone.Identifier", mark)
				file.writeStream("summary", "of the original")
				file.fileAttributesView<DosFileAttributeView>().setHidden(hidden)

				replaceFileContentsIfUnchanged(file, "extended".toByteArray(), "original".toByteArray())

				file.readText() shouldBe "extended"
				file.streams() shouldBe mapOf("Zone.Identifier" to mark)
				File("$file:Zone.Identifier").readText() shouldBe mark
				file.parent.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
			}
		}
	}

	test("gives no mark to a file that had none, nor to a new one").config(enabledIf = { streams }) {
		val dir = directory("zone-none")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }
		file.writeStream("summary", "of the original")

		replaceFileContents(file, "extended".toByteArray())
		replaceFileContents(dir.resolve("new.pdf"), "signed".toByteArray())

		file.streams() shouldBe emptyMap()
		dir.resolve("new.pdf").streams() shouldBe emptyMap()
	}

	test("replaces a file in one step whose mark it cannot take over, as one longer than any program writes").config(
		enabledIf = { streams },
	) {
		listOf(64 * 1024 to true, 64 * 1024 + 1 to false).forEach { (length, kept) ->
			withClue("$length bytes") {
				val file = directory("zone-$length").resolve("out.pdf").also { it.writeText("original") }
				file.writeStream("Zone.Identifier", "z".repeat(length))
				var moved = false

				replaceFileContents(file, "extended".toByteArray()) { replacement, target ->
					moved = true
					moveOver(replacement, target)
				}

				moved shouldBe true
				file.readText() shouldBe "extended"
				file.streams().keys shouldBe if (kept) setOf("Zone.Identifier") else emptySet()
			}
		}
	}

	test("gives a new file the permissions of a file written in place").config(enabledIf = { posix }) {
		val dir = directory("new-permissions")
		val writtenInPlace = dir.resolve("in-place.pdf").also { it.writeText("signed") }

		replaceFileContents(dir.resolve("out.pdf"), "signed".toByteArray())

		dir.resolve("out.pdf").getPosixFilePermissions() shouldBe writtenInPlace.getPosixFilePermissions()
	}

	test("replaces the file a symbolic link leads to, keeping the link").config(enabledIf = { links }) {
		val dir = directory("link")
		val file = dir.resolve("archive.pdf").also { it.writeText("original") }
		val link = dir.resolve("current.pdf").createSymbolicLinkPointingTo(file.fileName)

		replaceFileContents(link, "extended".toByteArray())

		link.isSymbolicLink() shouldBe true
		link.readSymbolicLink() shouldBe file.fileName
		file.readText() shouldBe "extended"
	}

	test("writes the file a dangling symbolic link names, keeping the link").config(enabledIf = { links }) {
		val dir = directory("dangling")
		val link = dir.resolve("current.pdf").createSymbolicLinkPointingTo(Path.of("archive.pdf"))

		replaceFileContents(link, "signed".toByteArray())

		link.isSymbolicLink() shouldBe true
		dir.resolve("archive.pdf").readText() shouldBe "signed"
	}

	test("follows a chain of as many symbolic links as it allows").config(enabledIf = { links }) {
		val dir = directory("chain")
		val file = dir.resolve("archive.pdf").also { it.writeText("original") }
		val start = (1..40).fold(file) { target, n ->
			dir.resolve("link-$n.pdf").createSymbolicLinkPointingTo(target.fileName)
		}

		replaceFileContents(start, "extended".toByteArray())

		file.readText() shouldBe "extended"
	}

	test("refuses a loop of symbolic links, leaving the links as they were").config(enabledIf = { links }) {
		val dir = directory("loop")
		val first = dir.resolve("first.pdf")
		val second = dir.resolve("second.pdf").createSymbolicLinkPointingTo(first.fileName)
		first.createSymbolicLinkPointingTo(second.fileName)

		val refused = shouldThrow<WriteRefusedException> { replaceFileContents(first, "signed".toByteArray()) }
		refused.refusal shouldBe WriteRefusedException.Refusal.LINK_LOOP
		refused.reason shouldBe "it is a loop of symbolic links, or a chain of too many"

		first.readSymbolicLink() shouldBe second.fileName
		second.readSymbolicLink() shouldBe first.fileName
		dir.listDirectoryEntries().map { it.name }.sorted() shouldContainExactly listOf("first.pdf", "second.pdf")
	}

	test("replaces a file that still holds the contents expected of it, leaving nothing else beside it") {
		val dir = directory("expected")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }

		replaceFileContentsIfUnchanged(file, "extended".toByteArray(), expectedContents = "original".toByteArray())

		file.readText() shouldBe "extended"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("leaves a file another program saved since it was read as that program saved it, and nothing beside it") {
		val dir = directory("saved-since")
		val file = dir.resolve("out.pdf").also { it.writeText("saved elsewhere") }
		var moved = false

		shouldThrow<ContentsChangedException> {
			replaceFileContents(file, "extended".toByteArray(), "original".toByteArray()) { _, _ -> moved = true }
		}

		moved shouldBe false
		file.readText() shouldBe "saved elsewhere"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("creates neither a file that is gone since it was read nor the directory it was in") {
		val dir = directory("gone")
		val file = dir.resolve("folder").resolve("out.pdf")

		shouldThrow<ContentsChangedException> {
			replaceFileContentsIfUnchanged(file, "extended".toByteArray(), "original".toByteArray())
		}

		dir.listDirectoryEntries().shouldBeEmpty()
	}

	test("writes a file with other names (hard links) in place only while it holds the contents expected of it") {
		val dir = directory("hard-links-expected")
		val file = dir.resolve("out.pdf").also { it.writeText("saved elsewhere") }
		val link = dir.resolve("link.pdf").createLinkPointingTo(file)

		shouldThrow<ContentsChangedException> {
			replaceFileContentsIfUnchanged(file, "extended".toByteArray(), "original".toByteArray())
		}
		link.readText() shouldBe "saved elsewhere"

		replaceFileContentsIfUnchanged(file, "extended".toByteArray(), "saved elsewhere".toByteArray())

		link.readText() shouldBe "extended"
		dir.listDirectoryEntries().map { it.name }.sorted() shouldContainExactly listOf("link.pdf", "out.pdf")
	}

	test("writes a file in place where no new file can be made only while it holds what is expected of it").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = directory("no-new-files-expected")
		val file = dir.resolve("out.pdf").also { it.writeText("saved elsewhere") }

		denyNewFiles(dir).use {
			shouldThrow<ContentsChangedException> {
				replaceFileContentsIfUnchanged(file, "extended".toByteArray(), "original".toByteArray())
			}
			file.readText() shouldBe "saved elsewhere"

			replaceFileContentsIfUnchanged(file, "extended".toByteArray(), "saved elsewhere".toByteArray())
		}

		file.readText() shouldBe "extended"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("leaves a file it cannot read as it is when contents are expected of it").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = directory("unreadable")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }
		val allowReading = denyReading(file)

		try {
			shouldThrow<ContentsChangedException> {
				replaceFileContentsIfUnchanged(file, "extended".toByteArray(), "original".toByteArray())
			}
		} finally {
			allowReading()
		}

		file.readText() shouldBe "original"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("writes into no device when contents are expected of it, as a device holds none").config(
		enabledIf = { windows || (System.getProperty("user.name") != "root" && Path.of("/dev/null").exists()) },
	) {
		val dir = directory("device-expected")
		val device = if (windows) dir.resolve("NUL") else Path.of("/dev/null")

		shouldThrow<ContentsChangedException> {
			replaceFileContentsIfUnchanged(device, "signed".toByteArray(), "original".toByteArray())
		}

		dir.listDirectoryEntries().shouldBeEmpty()
	}
})
