package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.file.InterProcessLock
import java.lang.ref.Reference
import kotlin.io.path.Path

/** The line [main] prints once it holds the lock. */
const val SETTINGS_LOCK_HELD = "The settings lock is held"

/**
 * Hold the lock on the file the first argument names, for [SettingsLockTest] to run in a JVM of its own as the other
 * OmniSign process.
 *
 * It prints [SETTINGS_LOCK_HELD] once it has the lock, and exits when its standard input ends. It never closes the
 * hold, so it is the operating system that releases the lock.
 */
fun main(args: Array<String>) {
	val hold = checkNotNull(InterProcessLock(Path(args.first()), "settings").tryAcquire()) { "The lock is taken" }
	check(hold.exclusive) { "The file cannot be locked" }
	println(SETTINGS_LOCK_HELD)
	System.`in`.readAllBytes()
	Reference.reachabilityFence(hold)
}
