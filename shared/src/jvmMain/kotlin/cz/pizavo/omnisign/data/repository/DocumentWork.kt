package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.crl.PemToDerConverter
import io.github.oshai.kotlinlogging.KotlinLogging
import org.bouncycastle.crypto.CryptoServicesRegistrar
import java.lang.management.ManagementFactory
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
 * it returns, [WorkCheckingCertificateFactory], [WorkCheckingNameStyle], [LimitedKeyConverter],
 * [VerificationWorkCheck] and [WorkCheckingProcessExecutor]. Once the time is used up, [check] throws a
 * [DocumentTooCostlyError]. They find the work through the thread, since DSS, when it extends a document, builds
 * the objects that would have to pass it on itself.
 *
 * Only the CPU time of the thread that calls [run] counts, not the clock on the wall: a wait for a timestamp
 * server or a revocation list costs the machine nothing, and neither does one for a busy processor. DSS works on
 * that thread alone. The issuer certificates and the revocation data it downloads have limits of their own (see
 * [AiaDownloadBudget] and [RevocationDownloadLimits]).
 *
 * @param limits What the operation may take.
 * @param clock The CPU time that the current thread has used, which a spec replaces by a clock of its own.
 */
class DocumentWork(private val limits: DocumentWorkLimits, private val clock: () -> Duration = ::threadTime) {

	private var used = Duration.ZERO
	private var startedAt = Duration.ZERO
	private var steps = 0
	private var expected = Duration.ZERO
	private var refusal: DocumentTooCostlyError? = null

	/**
	 * Run [block] as a part of the operation and return what it returns. What the parts take adds up, so an
	 * operation that changes its thread in between runs one part before and one after.
	 *
	 * Once a check has refused to go on, this throws that refusal whatever [block] made of it: a report made after
	 * something on the way swallowed it would lack what was left out.
	 *
	 * @throws DocumentTooCostlyError when the operation needs more than [limits] allow.
	 */
	fun <T> run(block: () -> T): T {
		val outer = running.get()
		LimitedKeyConverter.install()
		WorkCheckingNameStyle.install()
		WorkCheckingCrlReader.install()
		startedAt = clock()
		running.set(this)
		val outcome = try {
			runCatching(block)
		} finally {
			used += clock() - startedAt
			if (outer == null) running.remove() else running.set(outer)
		}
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
		if (used + (clock() - startedAt) + ahead >= limits.maxTime) {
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

	companion object {
		private const val STEPS_PER_CHECK = 256

		/** What an object written as text begins with. */
		private const val PEM_START = '-'.code.toByte()

		/** About how long it takes to compare one character, of names that are the same up to their last one. */
		private const val NANOSECONDS_PER_CHARACTER = 0.1

		private val threads = ManagementFactory.getThreadMXBean()

		private val running = ThreadLocal<DocumentWork>()

		init {
			CryptoServicesRegistrar.setServicesConstraints(
				VerificationWorkCheck(CryptoServicesRegistrar.getServicesConstraints())
			)
		}

		/** The work that the current thread does at the moment, or `null` when it does none. */
		fun current(): DocumentWork? = running.get()

		/** The CPU time that the current thread has used since it started. */
		private fun threadTime(): Duration = threads.currentThreadCpuTime.nanoseconds
	}
}
