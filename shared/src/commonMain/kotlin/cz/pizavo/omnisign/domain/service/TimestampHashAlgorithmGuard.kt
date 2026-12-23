package cz.pizavo.omnisign.domain.service

import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlin.time.Clock

/**
 * Decides whether the hash algorithm a configuration's timestamp server is set to may go into a
 * timestamp request, by the rules the signature's hash algorithm follows: the algorithms the
 * configuration disables are refused, and so is one the validation policy's expiration dates show
 * expired under a FAIL level, with any date the user has overridden taking precedence.
 *
 * Signing that adds a timestamp and extension ask before they reach the timestamp server, so that
 * neither sends a digest the configuration rules out.
 */
class TimestampHashAlgorithmGuard(
	private val algorithmExpirationChecker: AlgorithmExpirationChecker,
) {

	/**
	 * Why the timestamp server of [config] cannot be asked for a timestamp on [today], a day in UTC
	 * as [AlgorithmExpirationChecker.check] counts them, or `null` when it can or [config] names no
	 * timestamp server.
	 *
	 * An algorithm whose expiration date has passed under a WARN level is allowed, and a warning
	 * saying so, [MessageKey.TIMESTAMP_ALGORITHM_EXPIRED] as in the refusal under a FAIL level, is
	 * added to [warnings].
	 */
	fun refusal(
		config: ResolvedConfig,
		warnings: MutableList<LocalizableText>,
		today: LocalDate = Clock.System.todayIn(TimeZone.UTC),
	): ConfigurationError.InvalidConfiguration? {
		val hash = config.timestampServer?.hashAlgorithm ?: return null
		if (hash in config.disabledHashAlgorithms) {
			return ConfigurationError.InvalidConfiguration(
				LocalizableText.Literal("Timestamp hash algorithm ${hash.name} is disabled in the configuration"),
				details = "Choose another hash algorithm for the timestamp server, or enable ${hash.name}.",
			)
		}
		val constraints = config.validation.algorithmConstraints
		val expired = LocalizableText.of(
			MessageKey.TIMESTAMP_ALGORITHM_EXPIRED,
			hash.name,
			algorithmExpirationChecker.effectiveExpirationDate(hash, constraints).toString(),
		)
		return when (algorithmExpirationChecker.check(hash, constraints, today)) {
			AlgorithmStatus.EXPIRED_FAIL -> ConfigurationError.InvalidConfiguration(
				expired,
				details = "Choose another hash algorithm for the timestamp server, or lower the algorithm " +
						"expiration level to WARN to override.",
			)

			AlgorithmStatus.EXPIRED_WARN -> {
				warnings += expired
				null
			}

			AlgorithmStatus.VALID -> null
		}
	}
}
