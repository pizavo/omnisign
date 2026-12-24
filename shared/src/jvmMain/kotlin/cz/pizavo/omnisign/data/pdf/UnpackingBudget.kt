package cz.pizavo.omnisign.data.pdf

import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext

/**
 * Holds what PDFBox unpacks from one document to [limits].
 *
 * While [during] runs its operation, [LimitedFilter] reports to this budget whatever PDFBox unpacks in that coroutine,
 * for DSS too, which reads every PDF through PDFBox. A stream that goes over a limit is given up right there, before
 * the rest of it takes up memory, and [exceeded] tells of it from then on. Nothing is limited outside the operation.
 *
 * A stream counts once towards the limit for all streams, however often it is read: DSS reads a document again for
 * each of its signatures.
 *
 * One budget serves one operation, whose steps follow one another; it is not meant for several threads at a time.
 */
class UnpackingBudget(private val limits: UnpackingLimits) {

	private val counted = mutableSetOf<String>()
	private var unpacked = 0L

	/** Whether a stream was given up because it, or all streams together, went over a limit. */
	var exceeded = false
		private set

	/** Run [operation], which is all that is done with a document, with this budget in force on whatever threads. */
	suspend fun <T> during(operation: suspend () -> T): T {
		LimitedFilter.install()
		return withContext(inForce.asContextElement(this)) { operation() }
	}

	/**
	 * Refuse a stream that has unpacked, or says it will unpack, to [size] bytes if that is more than one stream may.
	 *
	 * @throws StreamTooLargeException When it is.
	 */
	fun check(size: Long) {
		if (size > limits.stream) refuse()
	}

	/**
	 * Count a stream that unpacked to [size] bytes, unless one with the same [identity] has been counted, and refuse it
	 * if all of them together now go over their limit.
	 *
	 * @throws StreamTooLargeException When they do.
	 */
	fun count(identity: String, size: Long) {
		if (!counted.add(identity)) return
		unpacked += size
		if (unpacked > limits.together) refuse()
	}

	/**
	 * Refuse a stream, and remember that.
	 *
	 * @throws StreamTooLargeException Always.
	 */
	fun refuse(): Nothing {
		exceeded = true
		throw StreamTooLargeException()
	}

	companion object {
		private val inForce = ThreadLocal<UnpackingBudget?>()

		/** The budget in force on this thread, or `null` when nothing limits what a stream unpacks to. */
		internal val current: UnpackingBudget? get() = inForce.get()
	}
}
