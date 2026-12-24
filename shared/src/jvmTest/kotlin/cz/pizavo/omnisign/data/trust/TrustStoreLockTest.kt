package cz.pizavo.omnisign.data.trust

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies [TrustStoreLock]: that it keeps a second holder out until the first one is done, that it waits for a
 * moment and then gives up, and that a file that cannot be locked still lets the store change, which is logged.
 *
 * A second lock on the same file in this JVM stands for that of another process. The JVM refuses it on every
 * platform, so what is checked here holds on all of them. That the operating system refuses it to another process
 * as well is not checked, as no spec starts one, and neither is what differs between the platforms: on Linux and
 * macOS the refused channel, once closed, also releases the lock the first one holds against other processes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrustStoreLockTest : FunSpec({

	timeout = 1.minutes.inWholeMilliseconds

	/** The path of a lock file in a new directory. */
	fun newLockFile(): Path = tempdir().toPath() / "contents.lock"

	/** What the lock logs while [action] runs. */
	suspend fun loggedDuring(action: suspend () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger(TrustStoreLock::class.java) as Logger
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		logger.addAppender(appender)
		try {
			action()
		} finally {
			logger.detachAppender(appender)
		}
		return appender.list.map { it.formattedMessage }
	}

	test("the lock keeps a second holder out until the first one is closed") {
		val file = newLockFile()
		val first = TrustStoreLock(file).tryAcquire().shouldNotBeNull()

		first.exclusive.shouldBeTrue()
		TrustStoreLock(file).tryAcquire().shouldBeNull()
		first.close()

		TrustStoreLock(file).tryAcquire().shouldNotBeNull().use { it.exclusive.shouldBeTrue() }
	}

	test("acquire waits for a holder that is done after a moment") {
		val file = newLockFile()
		val first = TrustStoreLock(file).tryAcquire().shouldNotBeNull()
		val waiting = async { TrustStoreLock(file).acquire() }
		delay(200.milliseconds)
		waiting.isCompleted.shouldBeFalse()

		first.close()

		waiting.await().shouldNotBeNull().use { it.exclusive.shouldBeTrue() }
	}

	test("acquire gives up on a holder that is not done in time") {
		val file = newLockFile()
		TrustStoreLock(file).tryAcquire().shouldNotBeNull().use {
			TrustStoreLock(file, attempts = 3).acquire().shouldBeNull()
		}
	}

	test("acquire waits between its attempts only, and closes the channel of each one that fails") {
		val file = newLockFile()
		val channel = mockk<FileChannel>(relaxUnitFun = true) { every { tryLock() } returns null }

		runTest {
			TrustStoreLock(file, attempts = 3, openLockFile = { channel }).acquire().shouldBeNull()
			currentTime shouldBe 100
		}
		runTest {
			TrustStoreLock(file).acquire().shouldNotBeNull().close()
			currentTime shouldBe 0
		}

		verify(exactly = 3) { channel.tryLock() }
		verify(exactly = 3) { channel.close() }
	}

	test("that a file cannot be locked is logged once, by a change and not by a read") {
		val file = newLockFile().createDirectory()
		val lock = TrustStoreLock(file)

		loggedDuring { lock.tryAcquire() }.shouldBeEmpty()
		loggedDuring { repeat(3) { lock.acquire() } }.single() shouldContain "Could not lock $file"
	}

	test("a lock file that cannot be opened gives a hold that is not exclusive") {
		val file = newLockFile().createDirectory()

		TrustStoreLock(file).acquire().shouldNotBeNull().use { it.exclusive.shouldBeFalse() }
	}

	test("a file system without locks gives a hold that is not exclusive, which leaves nothing open once closed") {
		listOf(IOException("Operation not supported"), UnsupportedOperationException()).forEach { refusal ->
			val channel = mockk<FileChannel>(relaxUnitFun = true) { every { tryLock() } throws refusal }
			val hold = TrustStoreLock(newLockFile(), openLockFile = { channel }).acquire().shouldNotBeNull()

			hold.exclusive.shouldBeFalse()
			hold.close()

			verify(exactly = 1) { channel.close() }
		}
	}

	test("a directory that does not exist is not created for the lock, and not logged") {
		val directory = tempdir().toPath() / "trusted-certs"

		loggedDuring {
			TrustStoreLock(directory / "contents.lock").acquire().shouldNotBeNull().use { it.exclusive.shouldBeFalse() }
		}.shouldBeEmpty()

		directory.exists().shouldBeFalse()
	}

	test("a channel that fails to close does not fail the change it guarded, and is logged") {
		val channel = mockk<FileChannel> {
			every { tryLock() } returns mockk<FileLock>()
			every { close() } throws IOException("The share is gone")
		}

		loggedDuring {
			TrustStoreLock(newLockFile(), openLockFile = { channel }).acquire().shouldNotBeNull().close()
		}.single() shouldContain "The share is gone"

		verify(exactly = 1) { channel.close() }
	}
})
