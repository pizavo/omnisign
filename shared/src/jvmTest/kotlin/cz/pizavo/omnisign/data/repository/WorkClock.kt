package cz.pizavo.omnisign.data.repository

import kotlin.time.Duration

/**
 * A clock for a [DocumentWork] in a spec, which shows [time] and goes on by [each] whenever it is read.
 */
class WorkClock(var time: Duration = Duration.ZERO, private val each: Duration = Duration.ZERO) : () -> Duration {

	/** How often the clock was read. */
	var reads = 0
		private set

	override fun invoke(): Duration {
		reads++
		return time.also { time += each }
	}
}
