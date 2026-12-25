package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.spi.DSSUtils
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObjectKey

/**
 * Holds what one document takes up in memory to [limits]: what PDFBox unpacks, the objects it builds, and what DSS
 * copies from them.
 *
 * While [during] runs its operation, [LimitedFilter] reports to this budget whatever PDFBox unpacks in that coroutine,
 * for DSS too, which reads every PDF through PDFBox. A stream that goes over a limit is given up right there, before
 * the rest of it takes up memory. The objects are counted by [countObjects] before the document is opened, and the
 * certificates and revocation data by [countCopies] while DSS reads them. [exceeded] tells of any of it from then on.
 * Nothing is limited outside the operation.
 *
 * A stream and a state of the document count once, however often they are read: DSS opens a document several times for
 * each of its signatures, in the state it was signed in and in the one before that.
 *
 * One budget serves one operation, whose steps follow one another; it is not meant for several threads at a time.
 */
class UnpackingBudget(private val limits: UnpackingLimits) {

	private val counted = mutableSetOf<String>()
	private val unlistedByState = mutableMapOf<String, Set<COSObjectKey>>()
	private var unpacked = 0L
	private var copied = 0L
	private var lastCopies: Any? = null
	private var lastCopied = 0L

	/** Whether something was given up because it went over a limit. */
	var exceeded = false
		private set

	/**
	 * Run [operation], which is all that is done with a document, with this budget in force on whatever threads.
	 *
	 * PDFBox keeps every name it has read in a table of the whole program, in case it meets the name again. The names
	 * of this document would stay there for good, so the table is emptied in the end. A name that is still in use
	 * remains what it is, and PDFBox puts it back when it reads it the next time.
	 */
	@Suppress("DEPRECATION")
	suspend fun <T> during(operation: suspend () -> T): T {
		LimitedFilter.install()
		return try {
			withContext(inForce.asContextElement(this)) { operation() }
		} finally {
			COSName.clearResources()
		}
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

	/**
	 * Refuse [document], which is about to be opened, if its objects take more memory than they may, unless they have
	 * been counted. Once anything went over a limit, every document is refused.
	 *
	 * @return The objects that the document refers to and has, but that no cross-reference lists
	 *   ([CountingParser.count]).
	 * @throws ObjectsTooLargeException When it is refused.
	 */
	fun countObjects(document: DSSDocument): Set<COSObjectKey> {
		if (exceeded) throw ObjectsTooLargeException()
		val state = document.getDigestValue(DigestAlgorithm.SHA256).toHexString()
		return unlistedByState.getOrPut(state) {
			val pdf = (document as? InMemoryDocument)?.bytes ?: DSSUtils.toByteArray(document)
			countAlone { CountingParser(pdf, it).count() }
		}
	}

	/**
	 * What [read] copies from the document for DSS to keep, which it tells a meter of. All such copies are held to the
	 * limit of the objects together. DSS drops the ones that equal those before, as an earlier state of the document
	 * often gives, so they do not count.
	 *
	 * @throws ObjectsTooLargeException When there are too many.
	 */
	internal fun <T : Any> countCopies(read: (ObjectMeter) -> T?): T? {
		val meter = ObjectMeter(limits.objects - copied + lastCopied)
		val copies = measure(meter, read)
		if (copies == null || copies == lastCopies) return copies
		lastCopies = copies
		lastCopied = meter.counted
		countKept(meter.counted)
		return copies
	}

	/**
	 * Count [bytes] that DSS keeps of the document until it is done with it, together with its copies.
	 *
	 * @throws ObjectsTooLargeException When there are too many now.
	 */
	internal fun countKept(bytes: Long) {
		copied += bytes
		if (copied > limits.objects) exceeded = true
		if (exceeded) throw ObjectsTooLargeException()
	}

	/**
	 * What [read] makes of a state of the document, which it tells a meter of. It is dropped with that state, so it is
	 * held to the limit of the objects by itself.
	 *
	 * @throws ObjectsTooLargeException When it takes too much.
	 */
	internal fun <T> countAlone(read: (ObjectMeter) -> T): T = measure(ObjectMeter(limits.objects), read)

	/**
	 * What [block] returns, unless [meter] is full afterwards, even where something on the way swallowed the refusal.
	 */
	private fun <T> measure(meter: ObjectMeter, block: (ObjectMeter) -> T): T {
		val result = try {
			block(meter)
		} finally {
			if (meter.isFull) exceeded = true
		}
		return if (exceeded) throw ObjectsTooLargeException() else result
	}

	companion object {
		private val inForce = ThreadLocal<UnpackingBudget?>()

		/** The budget in force on this thread, or `null` when nothing limits what a document takes. */
		internal val current: UnpackingBudget? get() = inForce.get()
	}
}
