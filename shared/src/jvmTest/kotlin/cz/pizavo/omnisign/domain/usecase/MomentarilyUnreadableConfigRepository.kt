package cz.pizavo.omnisign.domain.usecase

import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.SavingConfigRepository

/**
 * A [ConfigRepository] whose configuration cannot be read once and can be from then on, as when another program
 * lets go of its file or the network folder it is in comes back, and whose saves always work.
 *
 * @property stored The configuration it holds; a save replaces it.
 */
internal class MomentarilyUnreadableConfigRepository(var stored: AppConfig) : SavingConfigRepository {

	/** What [loadConfig] fails with while the configuration cannot be read. */
	val unreadable: ConfigurationError = ConfigurationError.unreadable("/home/alice/.config/omnisign/config.json")

	private var outOfReach = true

	override suspend fun loadConfig(): OperationResult<AppConfig> =
		if (outOfReach) {
			outOfReach = false
			unreadable.left()
		} else {
			stored.right()
		}

	/** The defaults stand in for a configuration that cannot be read, as in a process that has read none yet. */
	override suspend fun getCurrentConfig(): AppConfig = loadConfig().getOrElse { AppConfig() }

	override suspend fun saveConfig(config: AppConfig): OperationResult<Unit> {
		stored = config
		return Unit.right()
	}

	override suspend fun setActiveProfile(name: String?): OperationResult<Unit> =
		saveConfig(stored.copy(activeProfile = name))
}
