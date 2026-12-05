package cz.pizavo.omnisign.cli

import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository

/**
 * Read the global settings of a run, and the profile it runs under: the one [requested] names, or
 * the active profile when [requested] is `null`, or none when neither names one.
 *
 * A name the configuration has no profile for is refused with [ConfigurationError.profileNotFound]
 * rather than passed over, since the global settings alone may differ from the profile's in level,
 * timestamp server, disabled algorithms and trust anchors. When the name is the active profile's,
 * the error's details say how to choose another.
 *
 * With [requested] given, the configuration is read with [ConfigRepository.loadConfig], so a file
 * that cannot be read is reported as such, as the other commands that look a profile up report it,
 * rather than as a file without the profile. Without it, the run takes
 * [ConfigRepository.getCurrentConfig], whose defaults stand in for a file that cannot be read.
 *
 * @param requested The name `--profile` gives, or `null` when the option is left out.
 * @return The global settings and the profile, if any, or the error that refuses the run.
 */
suspend fun ConfigRepository.profileForRun(requested: String?): OperationResult<Pair<GlobalConfig, ProfileConfig?>> {
	val config = if (requested == null) getCurrentConfig() else loadConfig().getOrElse { return it.left() }
	val name = requested ?: config.activeProfile ?: return (config.global to null).right()
	config.profiles[name]?.let { return (config.global to it).right() }
	val error = ConfigurationError.profileNotFound(name)
	if (requested != null) return error.left()
	return error.copy(
		details = "It is the active profile. Choose another with 'omnisign config profile use <name>', " +
				"or none with 'omnisign config profile use none'."
	).left()
}
