package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.ades.policy.SigningKeyExpirationChecker
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A [SigningKeyExpirationChecker] whose clock stands still at [now], by default at a time no key a spec
 * signs with has expired at, so that no spec depends on the day it runs on.
 */
internal fun signingKeyCheckerAt(now: Instant = Instant.parse("2026-06-01T00:00:00Z")): SigningKeyExpirationChecker =
	SigningKeyExpirationChecker(
		clock = object : Clock {
			override fun now(): Instant = now
		},
	)
