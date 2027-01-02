package cz.pizavo.omnisign

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository

/**
 * A [ConfigRepository] for specs that keeps the configuration in memory. Another program can change it at any
 * moment through [stored], also while a change made through the repository has yet to come.
 *
 * @property stored The configuration it holds, which a change replaces.
 */
class InMemoryConfigRepository(@Volatile var stored: AppConfig = AppConfig()) : SavingConfigRepository {

	/** The error every save fails with, or `null` while saves work. */
	var saveFailure: ConfigurationError? = null

	/** What every save waits for before it saves or fails, as one waits for another program that is saving. */
	var beforeSave: suspend () -> Unit = {}

	/** How often the configuration was saved. */
	var saves = 0
		private set

	override suspend fun loadConfig(): OperationResult<AppConfig> = stored.right()

	override suspend fun getCurrentConfig(): AppConfig = stored

	override suspend fun saveConfig(config: AppConfig): OperationResult<Unit> {
		beforeSave()
		saveFailure?.let { return it.left() }
		stored = config
		saves++
		return Unit.right()
	}

	override suspend fun setActiveProfile(name: String?): OperationResult<Unit> =
		saveConfig(stored.copy(activeProfile = name))
}
