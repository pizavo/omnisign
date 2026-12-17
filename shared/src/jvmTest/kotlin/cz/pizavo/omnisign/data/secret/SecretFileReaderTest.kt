package cz.pizavo.omnisign.data.secret

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.createTempDirectory
import kotlin.io.path.createTempFile
import kotlin.io.path.getAttribute
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * Verifies the rules [SecretFileReader] applies before it takes a secret from a file, and how it
 * turns the file's content into the secret.
 *
 * Most tests give the reader a fake probe, so the rules about a file's owner, mode and file
 * system run on every operating system while the content still comes from a real temporary file.
 * The tests marked POSIX use the real probe and the real user id.
 *
 * A file the reader takes is checked for an access control list, which earns a warning once per file
 * in a process and never a refusal. The list comes from a fake probe, so no test sets a real one; only
 * the POSIX test asks the C library about a real file, which no test gives a list.
 */
class SecretFileReaderTest : FunSpec({

	val directory = tempdir().toPath()
	val ownUid = 1000L
	val isPosix = !System.getProperty("os.name").lowercase().contains("win")

	/** Facts of a file the rules accept, for a test to change one of. */
	fun safeFacts() = SecretFileFacts(
		isRegularFile = true,
		size = 6,
		ownerUid = ownUid,
		mode = 0b110_000_000,
		fileSystemType = "tmpfs",
	)

	/** Write [content] to a new file and return it. */
	fun secretFile(content: String): Path = createTempFile(directory, "secret").also { it.writeText(content) }

	/** A reader that sees [facts] for every file, runs as the user [uid] and asks [aclProbe] about an ACL. */
	fun readerSeeing(facts: SecretFileFacts, uid: Long? = ownUid, aclProbe: (Path) -> Boolean = { false }) =
		SecretFileReader(probe = { facts }, effectiveUid = { uid }, aclProbe = aclProbe)

	/** The events the reader logs while [block] runs, at every level from debug up. */
	fun eventsLoggedDuring(block: () -> Unit): List<ILoggingEvent> {
		val logbackLogger = LoggerFactory.getLogger(SecretFileReader::class.java.name) as Logger
		val previousLevel = logbackLogger.level
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		logbackLogger.level = Level.DEBUG
		try {
			block()
		} finally {
			logbackLogger.level = previousLevel
			logbackLogger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.toList()
	}

	/** Read [path], naming it in a refusal by its path alone. */
	fun SecretFileReader.readFile(path: Path) = read(path, "The file '$path'")

	test("takes the secret without the line break that ends the file") {
		readerSeeing(safeFacts()).readFile(secretFile("s3cret\n")).shouldBeRight().value shouldBe "s3cret"
	}

	test("takes a Windows line break off the end the same way") {
		readerSeeing(safeFacts()).readFile(secretFile("s3cret\r\n")).shouldBeRight().value shouldBe "s3cret"
	}

	test("takes only one line break off the end") {
		readerSeeing(safeFacts()).readFile(secretFile("s3cret\n\n")).shouldBeRight().value shouldBe "s3cret\n"
	}

	test("takes a file without a line break whole") {
		readerSeeing(safeFacts()).readFile(secretFile(" s3cret ")).shouldBeRight().value shouldBe " s3cret "
	}

	test("refuses a file that holds no secret") {
		listOf("", "\n", " \r\n").forAll { content ->
			readerSeeing(safeFacts()).readFile(secretFile(content)).shouldBeLeft().message shouldContain "is empty"
		}
	}

	test("refuses a file that does not exist") {
		val missing = directory.resolve("missing")

		readerSeeing(safeFacts()).readFile(missing).shouldBeLeft().message shouldBe
			"The file '$missing' does not exist."
	}

	test("refuses what is not a regular file") {
		readerSeeing(safeFacts().copy(isRegularFile = false)).readFile(secretFile("s3cret"))
			.shouldBeLeft().message shouldContain "is not a regular file"
	}

	test("refuses a file larger than 64 KiB") {
		val facts = safeFacts().copy(size = SecretFileReader.MAX_SIZE + 1L)

		readerSeeing(facts).readFile(secretFile("s3cret")).shouldBeLeft().message shouldContain "larger than 64 KiB"
	}

	test("refuses a file that grew larger than 64 KiB after it was checked") {
		val file = secretFile("x".repeat(SecretFileReader.MAX_SIZE + 1))

		readerSeeing(safeFacts()).readFile(file).shouldBeLeft().message shouldContain "larger than 64 KiB"
	}

	test("takes a secret of exactly 64 KiB") {
		val file = secretFile("x".repeat(SecretFileReader.MAX_SIZE))
		val facts = safeFacts().copy(size = SecretFileReader.MAX_SIZE.toLong())

		readerSeeing(facts).readFile(file).shouldBeRight().value.length shouldBe SecretFileReader.MAX_SIZE
	}

	test("refuses a file on a file system that holds a container's own files") {
		listOf("overlay", "fuse.fuse-overlayfs", "aufs").forAll { type ->
			readerSeeing(safeFacts().copy(fileSystemType = type)).readFile(secretFile("s3cret"))
				.shouldBeLeft().message shouldContain "Docker or Kubernetes secret"
		}
	}

	test("takes a file from a file system mounted for it, or one that is not named") {
		listOf("tmpfs", "ramfs", "ext4", "apfs", null).forAll { type ->
			readerSeeing(safeFacts().copy(fileSystemType = type)).readFile(secretFile("s3cret")).shouldBeRight()
		}
	}

	test("takes a file that only its owner, the user this process runs as, may access") {
		listOf(0b110_000_000, 0b100_000_000, 0b111_000_000).forAll { mode ->
			readerSeeing(safeFacts().copy(mode = mode)).readFile(secretFile("s3cret")).shouldBeRight()
		}
	}

	test("refuses a file of the user this process runs as that its group or others may access") {
		listOf(0b110_100_000, 0b110_010_000, 0b110_001_000, 0b110_000_100, 0b110_000_001).forAll { mode ->
			readerSeeing(safeFacts().copy(mode = mode)).readFile(secretFile("s3cret"))
				.shouldBeLeft().message shouldContain "chmod 600"
		}
	}

	test("names the refused mode in octal") {
		readerSeeing(safeFacts().copy(mode = 0b110_100_100)).readFile(secretFile("s3cret"))
			.shouldBeLeft().message shouldContain "has mode 0644"
	}

	test("takes a file of root that its group may at most read") {
		listOf(0b110_100_000, 0b100_100_000, 0b110_000_000, 0b100_000_000).forAll { mode ->
			readerSeeing(safeFacts().copy(ownerUid = 0, mode = mode)).readFile(secretFile("s3cret")).shouldBeRight()
		}
	}

	test("refuses a file of root that its group may write or execute, or others may access") {
		listOf(0b110_110_000, 0b110_101_000, 0b110_100_100, 0b100_100_001).forAll { mode ->
			readerSeeing(safeFacts().copy(ownerUid = 0, mode = mode)).readFile(secretFile("s3cret"))
				.shouldBeLeft().message shouldContain "chmod 640"
		}
	}

	test("holds a process that runs as root to the rules for a file of root") {
		val facts = safeFacts().copy(ownerUid = 0, mode = 0b110_100_000)

		readerSeeing(facts, uid = 0).readFile(secretFile("s3cret")).shouldBeRight()
	}

	test("refuses a file owned by another user, however strict its mode") {
		readerSeeing(safeFacts().copy(ownerUid = 1001)).readFile(secretFile("s3cret"))
			.shouldBeLeft().message shouldContain "chown 1000"
	}

	test("refuses a file when it is not known which user this process runs as") {
		readerSeeing(safeFacts(), uid = null).readFile(secretFile("s3cret"))
			.shouldBeLeft().message shouldContain "which user this process runs as"
	}

	test("refuses a file whose owner and mode the platform does not report") {
		val reader = SecretFileReader(probe = { throw UnsupportedOperationException() }, effectiveUid = { ownUid })

		reader.readFile(secretFile("s3cret")).shouldBeLeft().message shouldContain "cannot be checked"
	}

	test("refuses a file that is not UTF-8 text") {
		val file = createTempFile(directory, "secret").also { it.writeBytes(byteArrayOf(0x73, 0xC3.toByte(), 0x28)) }

		readerSeeing(safeFacts()).readFile(file).shouldBeLeft().message shouldContain "is not UTF-8 text"
	}

	test("keeps the secret out of what a refusal and a result print") {
		val refused = readerSeeing(safeFacts().copy(mode = 0b110_100_100)).readFile(secretFile("s3cret"))
		val taken = readerSeeing(safeFacts()).readFile(secretFile("s3cret"))

		refused.toString() shouldNotContain "s3cret"
		taken.toString() shouldNotContain "s3cret"
	}

	test("judges the file a symbolic link leads to").config(enabledIf = { isPosix }) {
		val target = secretFile("s3cret\n")
		val link = directory.resolve("link-to-secret").createSymbolicLinkPointingTo(target)
		var probed: Path? = null
		val reader = SecretFileReader(probe = { probed = it; safeFacts() }, effectiveUid = { ownUid })

		reader.readFile(link).shouldBeRight().value shouldBe "s3cret"
		probed shouldBe target.toRealPath()
	}

	test("knows the user this process runs as").config(enabledIf = { isPosix }) {
		val file = secretFile("s3cret")

		currentEffectiveUid() shouldBe (file.getAttribute("unix:uid") as Int).toUInt().toLong()
	}

	test("takes a secret from a real file only its owner may access").config(enabledIf = { isPosix }) {
		val file = secretFile("s3cret\n").also { it.setPosixFilePermissions(PosixFilePermissions.fromString("rw-------")) }
		val reader = SecretFileReader(probe = { SecretFileFacts.of(it).copy(fileSystemType = null) })

		reader.readFile(file).shouldBeRight().value shouldBe "s3cret"
	}

	test("refuses a real file others may read").config(enabledIf = { isPosix }) {
		val file = secretFile("s3cret\n").also { it.setPosixFilePermissions(PosixFilePermissions.fromString("rw-r--r--")) }
		val reader = SecretFileReader(probe = { SecretFileFacts.of(it).copy(fileSystemType = null) })

		reader.readFile(file).shouldBeLeft().message shouldContain "has mode 0644"
	}

	test("refuses a real directory").config(enabledIf = { isPosix }) {
		val subdirectory = createTempDirectory(directory, "secret")
			.also { it.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------")) }

		SecretFileReader().readFile(subdirectory).shouldBeLeft().message shouldContain "is not a regular file"
	}

	test("warns once in a process of each file it takes that carries an ACL, naming the file and how to see it") {
		val first = secretFile("s3cret")
		val second = secretFile("s3cret")

		val events = eventsLoggedDuring {
			readerSeeing(safeFacts(), aclProbe = { true }).readFile(first).shouldBeRight().value shouldBe "s3cret"
			readerSeeing(safeFacts(), aclProbe = { true }).readFile(first).shouldBeRight()
			readerSeeing(safeFacts(), aclProbe = { true }).readFile(second).shouldBeRight()
		}

		val warnings = events.filter { it.level == Level.WARN }.map { it.formattedMessage }
		warnings shouldBe listOf(first, second).map { file ->
			val realPath = file.toRealPath()
			"The file '$file' carries an access control list (ACL), which can give other users access to the " +
				"secret that its mode bits do not show. See whom it lets in with getfacl '$realPath' on Linux or " +
				"ls -le '$realPath' on macOS, and remove it unless they should read the secret."
		}
		warnings.forAll { it shouldNotContain "s3cret" }
	}

	test("takes a file without an ACL quietly, and one it cannot tell about with a debug message only") {
		val file = secretFile("s3cret")

		val events = eventsLoggedDuring {
			readerSeeing(safeFacts(), aclProbe = { false }).readFile(file).shouldBeRight().value shouldBe "s3cret"
			readerSeeing(safeFacts(), aclProbe = { throw IOException("getxattr failed with errno 13") })
				.readFile(file).shouldBeRight().value shouldBe "s3cret"
		}

		events.filter { it.level == Level.WARN }.shouldBeEmpty()
		val debug = events.single { it.level == Level.DEBUG }
		debug.formattedMessage shouldBe
			"The file '$file' was read without telling whether it carries an access control list"
		debug.throwableProxy.message shouldBe "getxattr failed with errno 13"
	}

	test("asks about an ACL only for a file it takes") {
		val asked = mutableListOf<Path>()
		val readable = safeFacts().copy(mode = 0b110_100_100)

		readerSeeing(readable, aclProbe = { asked.add(it) }).readFile(secretFile("s3cret")).shouldBeLeft()
		readerSeeing(safeFacts(), aclProbe = { asked.add(it) }).readFile(secretFile("\n")).shouldBeLeft()

		asked.shouldBeEmpty()
	}

	test("knows of no ACL on a system other than Linux and macOS, which reads no secret file") {
		hasExtendedAcl(secretFile("s3cret"), osName = "Windows 11") shouldBe false
	}

	test("fails to tell on Windows, which lacks the Linux and macOS functions").config(enabledIf = { !isPosix }) {
		val file = secretFile("s3cret")

		shouldThrow<IOException> { hasExtendedAcl(file, osName = "Linux") }.message shouldBe
			"The C library lacks getxattr"
		shouldThrow<IOException> { hasExtendedAcl(file, osName = "Mac OS X") }.message shouldBe
			"The C library lacks acl_get_file"
	}

	test("finds no ACL on a real file only its owner may access").config(enabledIf = { isPosix }) {
		val file = secretFile("s3cret").also { it.setPosixFilePermissions(PosixFilePermissions.fromString("rw-------")) }

		hasExtendedAcl(file.toRealPath()) shouldBe false
	}
})
