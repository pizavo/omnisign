package cz.pizavo.omnisign.data.service

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.getAttribute
import kotlin.io.path.isReadable
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/**
 * Verifies [FileRenewalLock]'s single-host mutual-exclusion semantics, and that an attempt made while the lock is
 * held through the same instance leaves the lock file alone, since closing a second channel on it would drop the
 * lock on Linux and macOS.
 */
class FileRenewalLockTest : FunSpec({

	val lockTable = Path("/proc/locks")

	/** Whether Linux lists a lock on [file], which it names by the number of the file's inode. */
	fun isLocked(file: Path): Boolean {
		val inode = file.getAttribute("unix:ino").toString()
		return lockTable.readLines().any { line -> line.split(' ').any { it.endsWith(":$inode") } }
	}

	test("grants the lock, refuses a second concurrent acquirer, and re-grants after release") {
		val lockFile = tempdir().toPath() / "renewal.lock"
		val lock = FileRenewalLock(lockFile)

		val first = lock.tryAcquire()
		first.shouldNotBeNull()

		lock.tryAcquire().shouldBeNull()

		first.close()

		val second = lock.tryAcquire()
		second.shouldNotBeNull()
		second.close()
	}

	test("creates the lock file's parent directories when they are missing") {
		val lockFile = tempdir().toPath() / "nested" / "deep" / "renewal.lock"
		val lock = FileRenewalLock(lockFile)

		val handle = lock.tryAcquire()
		handle.shouldNotBeNull()
		handle.close()
	}

	test("throws when the lock file's location cannot be created") {
		val occupied = tempdir().toPath() / "occupied"
		occupied.writeText("not a directory")
		val lockFile = occupied / "renewal.lock"
		val lock = FileRenewalLock(lockFile)

		shouldThrow<Exception> { lock.tryAcquire() }
	}

	test("grants the lock once its file can be created, after an attempt that failed") {
		val folder = tempdir().toPath() / "occupied"
		folder.writeText("not a directory")
		val lock = FileRenewalLock(folder / "renewal.lock")
		shouldThrow<Exception> { lock.tryAcquire() }
		folder.deleteExisting()

		lock.tryAcquire().shouldNotBeNull().close()
	}

	test("an attempt while this instance holds the lock does not open the lock file, which would drop the lock") {
		val lockFile = tempdir().toPath() / "renewal.lock"
		val lock = FileRenewalLock(lockFile)
		val held = lock.tryAcquire().shouldNotBeNull()
		lockFile.deleteExisting()

		lock.tryAcquire().shouldBeNull()

		lockFile.exists().shouldBeFalse()
		held.close()
	}

	test("an attempt while this instance holds the lock leaves it locked for other processes, as Linux lists it")
		.config(enabledIf = { lockTable.isReadable() }) {
			val lockFile = tempdir().toPath() / "renewal.lock"
			val lock = FileRenewalLock(lockFile)
			val held = lock.tryAcquire().shouldNotBeNull()
			isLocked(lockFile).shouldBeTrue()

			lock.tryAcquire().shouldBeNull()

			isLocked(lockFile).shouldBeTrue()
			held.close()
			isLocked(lockFile).shouldBeFalse()
		}

	test("grants the lock again once another holder of it has let it go") {
		val lockFile = tempdir().toPath() / "renewal.lock"
		val lock = FileRenewalLock(lockFile)
		val other = FileRenewalLock(lockFile).tryAcquire().shouldNotBeNull()
		lock.tryAcquire().shouldBeNull()
		other.close()

		lock.tryAcquire().shouldNotBeNull().close()
	}

	test("closing a handle a second time does not release the lock acquired since") {
		val lockFile = tempdir().toPath() / "renewal.lock"
		val lock = FileRenewalLock(lockFile)
		val first = lock.tryAcquire().shouldNotBeNull()
		first.close()
		val second = lock.tryAcquire().shouldNotBeNull()

		first.close()

		lock.tryAcquire().shouldBeNull()
		second.close()
	}
})
