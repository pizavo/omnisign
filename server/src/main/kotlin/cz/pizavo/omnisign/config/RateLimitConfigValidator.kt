package cz.pizavo.omnisign.config

/**
 * Validate the `rateLimiting` block of `server.yml` at server startup.
 *
 * Ktor's token bucket takes a zone's values as they are. With a [RateLimitConfig.Zone.limit] of 0 or
 * less, no request fits in the bucket, so the zone answers every request with `429 Too Many Requests`
 * for as long as the server runs: an `auth` zone with `limit: 0`, written to mean "no limit", keeps
 * everyone from signing in. With a [RateLimitConfig.Zone.refillPeriodSeconds] of 0 or less, the bucket
 * fills up again before every request, so the zone limits nothing while the configuration says it
 * does. Each fails startup instead, with a message that names the key and says what to write.
 *
 * Called from [cz.pizavo.omnisign.moduleWith] alongside the other startup config validators, so a bad
 * zone fails startup before the server answers a request.
 *
 * @param config The `rateLimiting` block, or `null` when `server.yml` has none and rate limiting is off.
 * @throws IllegalArgumentException When the `limit` or the `refillPeriodSeconds` of the `auth` or the
 *   `api` zone is 0 or less.
 */
fun validateRateLimitConfig(config: RateLimitConfig?) {
	if (config == null) return
	validateRateLimitZone("auth", config.auth)
	validateRateLimitZone("api", config.api)
}

/**
 * Validate [zone], the zone of `rateLimiting` that [key] names, as [validateRateLimitConfig] describes.
 *
 * @throws IllegalArgumentException When the zone's `limit` or `refillPeriodSeconds` is 0 or less.
 */
private fun validateRateLimitZone(key: String, zone: RateLimitConfig.Zone) {
	require(zone.limit >= 1) {
		"rateLimiting.$key.limit is ${zone.limit}, which would answer every request in the zone with 429 Too Many " +
			"Requests. Set it to the number of requests one address may make in each refill period, 1 or more, or " +
			"remove the rateLimiting block to turn rate limiting off."
	}
	require(zone.refillPeriodSeconds >= 1) {
		"rateLimiting.$key.refillPeriodSeconds is ${zone.refillPeriodSeconds}, which would refill the zone's " +
			"quota before every request, so that it would limit nothing. Set it to the length of the refill " +
			"period in seconds, 1 or more."
	}
}
