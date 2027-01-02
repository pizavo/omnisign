package cz.pizavo.omnisign.data.repository

import arrow.core.left
import cz.pizavo.omnisign.data.file.InterProcessLock
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Path
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.createParentDirectories

/**
 * The lock under which the settings that OmniSign keeps in files are changed, from the read a change builds on to
 * its save, so that two changes made at the same time both last: neither is built on settings that the other one
 * then replaces.
 *
 * It keeps two kinds of callers apart. A [Mutex] orders those of this process, which the operating systems do not
 * keep apart reliably, and an [InterProcessLock] keeps out the other OmniSign processes of the account, as the
 * desktop app, the CLI and the scheduled renewal change the same settings. It is a lock on the settings as a whole
 * rather than on one file of them, so that it can guard all the settings files of a folder at once; for that, a
 * process has a single instance, which the DI graph gives it. Reading takes no lock, as each file is replaced in one
 * step.
 *
 * Whoever holds it keeps everybody else waiting, other programs for a few seconds only, after which their change
 * fails. So nothing that waits for a person or a network runs under it. A change may take the lock of the trust
 * store while it holds this one, never the other way round, as two changes could then wait for each other.
 *
 * @param processLock The lock that the other processes respect.
 */
class SettingsLock internal constructor(private val processLock: InterProcessLock) {

	/** The lock on the file [lockFile], which is created with its folder for the first change. */
	constructor(lockFile: Path) : this(InterProcessLock(lockFile, guarded = "settings"))

	private val mutex = Mutex()

	/** Marks the coroutine that holds this lock, by a key of its own for each lock. */
	private val heldKey = object : CoroutineContext.Key<Held> {}

	/** In the context of the coroutine that makes a change under this lock. */
	private inner class Held : AbstractCoroutineContextElement(heldKey)

	/**
	 * Run [change] while nobody else changes the settings, as far as their folder allows a lock.
	 *
	 * @param change The change, from the read it builds on to its save.
	 * @return What [change] returned, or [ConfigurationError.busy] without running it when another process did not
	 *   release the lock in time.
	 * @throws IllegalStateException When the caller is a change that holds this lock already: it would wait for
	 *   itself for ever.
	 */
	suspend fun <T> withLock(change: suspend () -> OperationResult<T>): OperationResult<T> {
		check(currentCoroutineContext()[heldKey] == null) {
			"The settings cannot be changed from within a change of the settings, which it would wait for"
		}
		return withContext(Held()) {
			mutex.withLock {
				createFolder()
				when (val hold = processLock.acquire()) {
					null -> ConfigurationError.busy(processLock.lockFile.toAbsolutePath().toString()).left()
					else -> hold.use { change() }
				}
			}
		}
	}

	/**
	 * Create the folder of the lock file, so that the very first changes are kept apart too. Where it cannot be
	 * created there is nothing to keep apart, and the change says why it cannot be saved there.
	 */
	private fun createFolder() {
		runCatching { processLock.lockFile.createParentDirectories() }
	}
}
