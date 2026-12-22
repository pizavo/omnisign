package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.port.RenewalLock
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createParentDirectories

private val logger = KotlinLogging.logger {}

/**
 * [RenewalLock] backed by an exclusive OS advisory lock ([FileChannel.tryLock]) on a single lock
 * file — by convention `renewal.lock` beside the application configuration.
 *
 * A second renewal process (CLI or headless desktop) that starts while one is still running fails
 * to acquire the lock and skips, so the same documents are never re-timestamped concurrently. The
 * lock is released when the returned handle is closed and, as a backstop, by the OS when the
 * holding process exits.
 *
 * While this instance holds the lock, a further attempt through it is refused before the lock file is
 * touched. On Linux and macOS the OS releases a process's locks on a file as soon as the process closes
 * any channel on it, so an attempt that opened a second one, only to be refused, would drop the lock on
 * closing it, and another process could start renewing the same documents. This holds within one
 * instance, so a process needs a single one for a lock file, which the DI graph gives it.
 *
 * If the lock file cannot be created or locked at all — an unusual filesystem, a permission
 * problem — acquisition **fails closed**: the cause is logged and rethrown so the caller aborts the
 * run and reports the failure, rather than re-timestamping documents without the lock's protection.
 * Genuine contention (another run already holds the lock) is *not* an error: it returns `null`.
 *
 * @param lockFile Absolute path to the lock file.
 */
class FileRenewalLock(private val lockFile: Path) : RenewalLock {

	/** Whether the lock is held, or being acquired, through this instance. */
	private val taken = AtomicBoolean(false)

	override fun tryAcquire(): AutoCloseable? {
		if (!taken.compareAndSet(false, true)) return null
		var handle: AutoCloseable? = null
		try {
			handle = openAndLock()
		} finally {
			if (handle == null) taken.set(false)
		}
		return handle
	}

	/**
	 * Open the lock file, creating it when it is missing, and lock it.
	 *
	 * @return A handle that releases the lock, once however often it is closed, or `null` when another
	 *   process, or another instance in this one, holds it.
	 */
	private fun openAndLock(): AutoCloseable? {
		val channel = try {
			lockFile.createParentDirectories()
			FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
		} catch (e: Exception) {
			logger.error(e) { "Could not open renewal lock file $lockFile" }
			throw e
		}
		return try {
			val lock = channel.tryLock()
			if (lock == null) {
				channel.close()
				null
			} else {
				AutoCloseable {
					if (channel.isOpen) {
						try {
							channel.use { lock.release() }
						} finally {
							taken.set(false)
						}
					}
				}
			}
		} catch (_: OverlappingFileLockException) {
			channel.close()
			null
		} catch (e: Exception) {
			channel.close()
			logger.error(e) { "Could not acquire renewal lock $lockFile" }
			throw e
		}
	}
}
