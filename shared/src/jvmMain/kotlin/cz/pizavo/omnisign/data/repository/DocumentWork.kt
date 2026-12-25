package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.crl.PemToDerConverter
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.withContext
import org.bouncycastle.crypto.CryptoServicesRegistrar
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

private val logger = KotlinLogging.logger {}

/**
 * The computing time that one document operation has taken, held to [limits].
 *
 * DSS cannot be stopped from outside, and a document can be made so that checking it takes hours, for one because
 * DSS compares each certificate with every other. So OmniSign puts objects of its own where DSS calls back in the
 * middle of its work, and each of them asks [current] whether to go on: [WorkCheckingCertificateSource],
 * [WorkCheckingRevocationDataVerifier], [WorkCheckingCrlReader], [WorkCheckingPdfSignatureService] with the reader
 * it returns and [RevisionWorkCheck], [WorkCheckingCertificateFactory] with the certificates it returns,
 * [WorkCheckingNameStyle], [LimitedKeyConverter], [VerificationWorkCheck] and [WorkCheckingProcessExecutor] with
 * its [WorkCheckingDiagnosticData]. OmniSign's own loops over what a document holds ask as well. Once the time is
 * used up, [check] throws a [DocumentTooCostlyError]. They find the work through the thread, since DSS, when it
 * extends a document, builds the objects that would have to pass it on itself.
 *
 * Everything counts that is done with the document from the first byte read to the report, on whatever threads the
 * operation runs, but only their CPU time while they run it, not the clock on the wall: a wait for a timestamp
 * server, a password or a revocation list costs the machine nothing, and neither does one for a busy processor. DSS
 * works on the thread that calls it. The issuer certificates and the revocation data it downloads, on threads of
 * their own, have limits of their own (see [AiaDownloadBudget] and [RevocationDownloadLimits]).
 *
 * @param limits What the operation may take.
 * @param clock The CPU time that the current thread has used, which a spec replaces by a clock of its own.
 */
class DocumentWork(private val limits: DocumentWorkLimits, private val clock: () -> Duration = ::threadTime) {

	private val nanosecondsBefore = AtomicLong()
	private var steps = 0
	private var expected = Duration.ZERO

	@Volatile
	private var refusal: DocumentTooCostlyError? = null

	/**
	 * Run [operation], which is all that is done with a document, and return what it returns. What it computes counts
	 * on each thread that runs a part of it, and what it waits for does not.
	 *
	 * Once a check has refused to go on, this throws that refusal whatever [operation] made of it: a report made
	 * after something on the way swallowed it would lack what was left out.
	 *
	 * @throws DocumentTooCostlyError when the operation needs more than [limits] allow.
	 */
	suspend fun <T> during(operation: suspend () -> T): T {
		LimitedKeyConverter.install()
		WorkCheckingNameStyle.install()
		WorkCheckingCrlReader.install()
		val outcome = withContext(Measurement(this)) { runCatching { operation() } }
		refusal?.let { throw it }
		return outcome.getOrThrow()
	}

	/**
	 * Throw unless the time taken so far and [ahead] together stay below the limit.
	 *
	 * @param ahead About how long the step that follows takes, for one that calls nothing back until it is done.
	 */
	fun check(ahead: Duration = Duration.ZERO) {
		refusal?.let { throw it }
		val here = shift.get()?.takeIf { it.work === this }?.time() ?: Duration.ZERO
		if (nanosecondsBefore.get().nanoseconds + here + ahead >= limits.maxTime) {
			val reason = "It takes more than ${limits.maxTime} of computing time to check this document."
			logger.warn { "Refused a document as too costly to check. $reason" }
			throw DocumentTooCostlyError(reason).also { refusal = it }
		}
	}

	/** [check] once in [STEPS_PER_CHECK] calls, for a step so small that reading the clock would cost more. */
	fun step() {
		if (++steps % STEPS_PER_CHECK == 0) check()
	}

	/**
	 * [check] before a step that compares each of [count] things with every other.
	 *
	 * @param characters How many characters the names of all of them have together, for things compared by name.
	 * @param nanosecondsEach About how long one comparison takes, apart from its characters.
	 */
	fun checkBeforeComparing(count: Int, characters: Long, nanosecondsEach: Double) {
		check(ahead = ((nanosecondsEach * count + NANOSECONDS_PER_CHARACTER * characters) * count).nanoseconds)
	}

	/**
	 * [check] before DSS works with [encoded], a certificate, a revocation list, an OCSP answer, a signature or a
	 * timestamp. What [Asn1WorkEstimate] says of all of them so far counts together, because DSS may work with one
	 * after the other without calling back.
	 *
	 * @param encoded The object as the document or a server gave it, also one written as text (PEM).
	 */
	fun checkBeforeReading(encoded: ByteArray) {
		val binary = if (encoded.firstOrNull() == PEM_START) {
			runCatching { PemToDerConverter.convert(encoded) }.getOrDefault(encoded)
		} else {
			encoded
		}
		expected += Asn1WorkEstimate(binary).time
		check(ahead = expected)
	}

	/** The time in which one thread runs a part of [work] without a break, from now on. */
	private class Shift(val work: DocumentWork) {

		private val startedAt = work.clock()

		/** How much CPU time the thread has used in this shift. */
		fun time(): Duration = work.clock() - startedAt
	}

	/**
	 * Has [work] count what each thread computes while it runs a part of the coroutine that this belongs to.
	 *
	 * A coroutine may enter a thread that already works for it, as one that calls another does. The time goes on
	 * then instead of counting twice.
	 */
	private class Measurement(private val work: DocumentWork) : ThreadContextElement<Shift?> {

		override val key: CoroutineContext.Key<Measurement> get() = Key

		override fun updateThreadContext(context: CoroutineContext): Shift? {
			val outer = shift.get()
			if (outer?.work !== work) shift.set(Shift(work))
			return outer
		}

		override fun restoreThreadContext(context: CoroutineContext, oldState: Shift?) {
			val ended = shift.get()
			if (ended === oldState) return
			if (ended != null) work.nanosecondsBefore.addAndGet(ended.time().inWholeNanoseconds)
			if (oldState == null) shift.remove() else shift.set(oldState)
		}

		companion object Key : CoroutineContext.Key<Measurement>
	}

	companion object {
		private const val STEPS_PER_CHECK = 256

		/** What an object written as text begins with. */
		private const val PEM_START = '-'.code.toByte()

		/** About how long it takes to compare one character, of names that are the same up to their last one. */
		private const val NANOSECONDS_PER_CHARACTER = 0.1

		private val threads = ManagementFactory.getThreadMXBean()

		private val shift = ThreadLocal<Shift?>()

		init {
			CryptoServicesRegistrar.setServicesConstraints(
				VerificationWorkCheck(CryptoServicesRegistrar.getServicesConstraints())
			)
		}

		/** The work that the current thread does at the moment, or `null` when it does none. */
		fun current(): DocumentWork? = shift.get()?.work

		/** The CPU time that the current thread has used since it started. */
		private fun threadTime(): Duration = threads.currentThreadCpuTime.nanoseconds
	}
}
