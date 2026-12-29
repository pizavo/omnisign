package cz.pizavo.omnisign.domain.model.config

/**
 * This configuration without the [AlgorithmConstraintsConfig.policyUpdateDate] of its global settings and of every
 * profile, for a configuration of the CLI and the desktop app.
 *
 * Neither app has ever had an option for that date. Earlier versions wrote the current date there whenever a level
 * or an expiration date changed, and an algorithm that had expired between the validation policy's own update date
 * and that day was then rejected, where the policy only warns. So the date is left out wherever such a
 * configuration is read or imported, nothing goes by it, and the next save writes none. The `signing.yml` of a
 * server is not read through this, as its operator sets the date on purpose.
 */
fun AppConfig.withoutPolicyUpdateDates(): AppConfig = copy(
	global = global.withoutPolicyUpdateDate(),
	profiles = profiles.mapValues { (_, profile) -> profile.withoutPolicyUpdateDate() },
)

/** These global settings without a policy update date, as [AppConfig.withoutPolicyUpdateDates] describes. */
fun GlobalConfig.withoutPolicyUpdateDate(): GlobalConfig = copy(validation = validation.withoutPolicyUpdateDate())

/** This profile without a policy update date, as [AppConfig.withoutPolicyUpdateDates] describes. */
fun ProfileConfig.withoutPolicyUpdateDate(): ProfileConfig = copy(validation = validation?.withoutPolicyUpdateDate())

/** These validation settings without a policy update date, as [AppConfig.withoutPolicyUpdateDates] describes. */
private fun ValidationConfig.withoutPolicyUpdateDate(): ValidationConfig =
	copy(algorithmConstraints = algorithmConstraints.copy(policyUpdateDate = null))
