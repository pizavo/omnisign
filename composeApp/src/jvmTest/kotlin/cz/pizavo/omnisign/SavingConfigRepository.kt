package cz.pizavo.omnisign

import arrow.core.flatMap
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import io.mockk.coEvery
import io.mockk.mockk

/**
 * A [ConfigRepository] for specs whose change of the configuration is a read and a save of their own, so that a
 * spec can stand in for either and look at what is saved, and at whether anything is.
 */
interface SavingConfigRepository : ConfigRepository {

	/** Save [config] in the place of the stored configuration. */
	suspend fun saveConfig(config: AppConfig): OperationResult<Unit>

	override suspend fun changeConfig(
		change: suspend (AppConfig) -> OperationResult<AppConfig>,
	): OperationResult<AppConfig> = changeBySaving(change)
}

/**
 * A mock of a [SavingConfigRepository] with the answers [stubs] gives it, whose change of the configuration is
 * [changesBySaving] already.
 */
fun savingConfigRepository(stubs: SavingConfigRepository.() -> Unit = {}): SavingConfigRepository = mockk {
	changesBySaving()
	stubs()
}

/**
 * Have this mock change the configuration as the real repositories do, but through the answers it has for
 * [ConfigRepository.loadConfig] and [SavingConfigRepository.saveConfig]. A spec that clears its mocks calls it
 * again.
 */
fun SavingConfigRepository.changesBySaving() {
	val repository = this
	coEvery { repository.changeConfig(any()) } coAnswers { repository.changeBySaving(firstArg()) }
}

/**
 * Have this mock load [initial], and once a configuration is saved, the one saved last.
 */
fun SavingConfigRepository.holding(initial: AppConfig) {
	val repository = this
	var stored = initial
	coEvery { repository.loadConfig() } answers { stored.right() }
	coEvery { repository.saveConfig(any()) } answers {
		stored = firstArg()
		Unit.right()
	}
}

/**
 * Save [config] in the place of whatever this repository holds, as another program may do at any moment.
 */
suspend fun ConfigRepository.store(config: AppConfig): OperationResult<AppConfig> = changeConfig { config.right() }

/**
 * Save what [change] makes of the configuration this repository loads, or return the error of whichever fails.
 */
private suspend fun SavingConfigRepository.changeBySaving(
	change: suspend (AppConfig) -> OperationResult<AppConfig>,
): OperationResult<AppConfig> =
	loadConfig().flatMap { change(it) }.flatMap { changed -> saveConfig(changed).map { changed } }
