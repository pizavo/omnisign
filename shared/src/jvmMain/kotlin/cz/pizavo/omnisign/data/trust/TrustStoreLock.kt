package cz.pizavo.omnisign.data.trust

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.delay
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

private val logger = KotlinLogging.logger {}

/** How often [TrustStoreLock.acquire] tries to lock the file before it gives up: for about five seconds. */
private const val LOCK_ATTEMPTS = 100

/** How long [TrustStoreLock.acquire] waits before it tries again. */
private val LOCK_RETRY_DELAY = 50.milliseconds

/**
 * The lock that a [FileTrustStore] holds while it changes its directory, so that OmniSign processes which
 * share the directory, as the desktop app and the CLI do, change it one after another, each building on what
 * the one before it wrote.
 *
 * It is an exclusive lock of the operating system ([FileChannel.tryLock]) on [lockFile], an empty file that
 * stays in the directory once it is there: were it deleted, one process could hold the lock on the deleted
 * file and another one on its successor. The system releases the lock when the [Hold] is closed, and also when
 * the process ends without closing it.
 *
 * Within one process the platforms do not agree on what a second channel on the file does. The JVM refuses it
 * the lock everywhere, but on Linux and macOS closing that channel also releases the lock that the first one
 * holds against other processes, which it does not on Windows. A process therefore needs a single store for a
 * directory, which the DI graph gives it, and that store takes the lock for one change at a time.
 *
 * Where the file cannot be locked at all, as on a network share without locks, the store has to work all the
 * same. The [Hold] is then not [exclusive][Hold.exclusive], and [acquire] logs a warning once: two processes
 * that change the store in the same instant can then undo each other's change.
 *
 * @property lockFile The file to lock, created when it does not exist.
 * @param attempts How often [acquire] tries before it gives up.
 * @param openLockFile Opens [lockFile] for locking; specs pass one whose file cannot be locked.
 */
class TrustStoreLock(
	val lockFile: Path,
	private val attempts: Int = LOCK_ATTEMPTS,
	private val openLockFile: (Path) -> FileChannel = {
		FileChannel.open(it, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
	},
) {

	/** Whether the warning that the file cannot be locked has been logged. */
	private val warned = AtomicBoolean(false)

	/**
	 * The right to change the directory, until it is closed.
	 *
	 * @property refusal Why the file could not be locked, or `null` when it is locked.
	 */
	class Hold internal constructor(
		private val channel: FileChannel?,
		internal val refusal: Exception?,
	) : AutoCloseable {

		/** Whether every other process is kept from changing the directory meanwhile. */
		val exclusive: Boolean get() = refusal == null

		/** Release the lock. That it cannot be released cleanly is logged only, as the change is made by then. */
		override fun close() {
			try {
				channel?.close()
			} catch (e: IOException) {
				logger.warn { "Could not close the trust store's lock file: $e" }
			}
		}
	}

	/**
	 * Lock the file, waiting for a moment while another process holds it. That it cannot be locked at all is
	 * logged, unless the directory does not exist yet, which then holds nothing to lose.
	 *
	 * @return The right to change the directory, or `null` when another process still held the lock at the
	 *   last attempt.
	 */
	suspend fun acquire(): Hold? {
		repeat(attempts) { attempt ->
			if (attempt > 0) delay(LOCK_RETRY_DELAY)
			tryAcquire()?.let { hold ->
				if (hold.refusal != null && hold.refusal !is NoSuchFileException) warnOnce(hold.refusal)
				return hold
			}
		}
		return null
	}

	/** Lock the file as [acquire] does, but give `null` at once when another process holds it, and log nothing. */
	fun tryAcquire(): Hold? {
		val channel = try {
			openLockFile(lockFile)
		} catch (e: Exception) {
			return Hold(channel = null, refusal = e)
		}
		val lock = try {
			channel.tryLock()
		} catch (_: OverlappingFileLockException) {
			null
		} catch (e: Exception) {
			return Hold(channel, refusal = e)
		}
		if (lock == null) {
			channel.close()
			return null
		}
		return Hold(channel, refusal = null)
	}

	/** Log, the first time only, that the file cannot be locked, for the reason [refusal] gives. */
	private fun warnOnce(refusal: Exception) {
		if (warned.compareAndSet(false, true)) {
			logger.warn {
				"Could not lock $lockFile; a change another OmniSign process makes to the trust store at the same " +
					"time may be lost: $refusal"
			}
		}
	}
}
