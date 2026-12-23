package cz.pizavo.omnisign.data.service

import java.lang.ref.Reference
import kotlin.io.path.Path

/** The line [main] prints once it holds the lock. */
const val RENEWAL_LOCK_HELD = "The renewal lock is held"

/**
 * Hold the renewal lock on the file the first argument names, for [FileRenewalLockTest] to run in a JVM of its own as
 * the other renewal process.
 *
 * It prints [RENEWAL_LOCK_HELD] once it has the lock, and exits when its standard input ends. It never closes the
 * handle, so it is the operating system that releases the lock.
 */
fun main(args: Array<String>) {
	val handle = checkNotNull(FileRenewalLock(Path(args.first())).tryAcquire()) { "The renewal lock is taken" }
	println(RENEWAL_LOCK_HELD)
	System.`in`.readAllBytes()
	Reference.reachabilityFence(handle)
}
