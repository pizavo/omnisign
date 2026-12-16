package cz.pizavo.omnisign.config

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain

/**
 * Unit tests for [validateRateLimitConfig].
 *
 * No `rateLimiting` block, the default zones, and a zone of one request a second are accepted. A zone whose `limit`
 * is 0 or less, which would answer every request with 429, and one whose `refillPeriodSeconds` is 0 or less, which
 * would limit nothing, fail startup with a message that names the key, in the `auth` and in the `api` zone alike.
 */
class RateLimitConfigValidatorTest : FunSpec({

	val zone = RateLimitConfig.Zone(limit = 20, refillPeriodSeconds = 60)

	test("accepts no rateLimiting block, the default zones, and one request a second") {
		shouldNotThrowAny {
			validateRateLimitConfig(null)
			validateRateLimitConfig(RateLimitConfig())
			val oneASecond = RateLimitConfig.Zone(limit = 1, refillPeriodSeconds = 1)
			validateRateLimitConfig(RateLimitConfig(auth = oneASecond, api = oneASecond))
		}
	}

	test("rejects a limit of 0 or less in either zone, naming the key and the 429 it would cause") {
		for (limit in listOf(0, -1)) {
			for ((key, config) in listOf(
				"auth" to RateLimitConfig(auth = zone.copy(limit = limit)),
				"api" to RateLimitConfig(api = zone.copy(limit = limit)),
			)) {
				val ex = shouldThrow<IllegalArgumentException> { validateRateLimitConfig(config) }
				withClue("$key $limit") {
					ex.message!! shouldContain "rateLimiting.$key.limit is $limit,"
					ex.message!! shouldContain "429 Too Many Requests"
					ex.message!! shouldContain "1 or more"
				}
			}
		}
	}

	test("rejects a refill period of 0 or less in either zone, naming the key and saying it would limit nothing") {
		for (seconds in listOf(0L, -5L)) {
			for ((key, config) in listOf(
				"auth" to RateLimitConfig(auth = zone.copy(refillPeriodSeconds = seconds)),
				"api" to RateLimitConfig(api = zone.copy(refillPeriodSeconds = seconds)),
			)) {
				val ex = shouldThrow<IllegalArgumentException> { validateRateLimitConfig(config) }
				withClue("$key $seconds") {
					ex.message!! shouldContain "rateLimiting.$key.refillPeriodSeconds is $seconds,"
					ex.message!! shouldContain "limit nothing"
					ex.message!! shouldContain "1 or more"
				}
			}
		}
	}
})
