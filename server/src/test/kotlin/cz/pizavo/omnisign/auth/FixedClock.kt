package cz.pizavo.omnisign.auth

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Test-only fixed-time [Clock]. Tests advance the clock manually with [advance] to
 * exercise time-dependent code paths without sleeping.
 */
internal class FixedClock(private var current: Instant) : Clock {
    override fun now(): Instant = current

    /** Move the clock forward by [duration]. */
    fun advance(duration: Duration) {
        current += duration
    }
}
