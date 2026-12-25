package cz.pizavo.omnisign.domain.usecase

import arrow.core.flatMap
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.disabledDefaultError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository

/**
 * Use case for updating the global (default) configuration.
 */
class SetGlobalConfigUseCase(
    private val configRepository: ConfigRepository
) {
    /**
     * Apply [update] to the current global config and persist it.
     *
     * Returns an error when the updated config would disable the currently selected
     * default hash or encryption algorithm, since that would make every subsequent
     * resolution fail immediately, as [disabledDefaultError] describes, and when the stored
     * configuration cannot be read ([ConfigRepository.loadConfig]). Nothing is saved then.
     *
     * @param update A transformation applied to the existing [GlobalConfig].
     * @return Unit on success or an error.
     */
    suspend operator fun invoke(update: GlobalConfig.() -> GlobalConfig): OperationResult<Unit> =
        updated(update).flatMap { configRepository.saveConfig(it) }

    /**
     * Whether [invoke] refuses [update] for its algorithms, or because the stored configuration cannot be
     * read, found out without saving anything.
     *
     * A caller that stores something for the settings before they are saved, such as a password in the
     * credential store, asks this first, so that settings that are refused leave nothing behind. [invoke]
     * then reads the configuration again and applies [update] to what is stored by that time.
     *
     * @param update The transformation that is to be saved.
     * @return Unit when nothing known now stands in the way, or the error [invoke] would return.
     */
    suspend fun check(update: GlobalConfig.() -> GlobalConfig): OperationResult<Unit> =
        updated(update).map { }

    /**
     * The stored configuration, as it is read now, with [update] applied to its global config, or the error
     * that refuses it before anything is saved, as [invoke] describes.
     */
    private suspend fun updated(update: GlobalConfig.() -> GlobalConfig): OperationResult<AppConfig> {
        val current = configRepository.loadConfig().getOrElse { return it.left() }
        val updated = current.copy(global = current.global.update())
        updated.global.disabledDefaultError()?.let { return it.left() }
        return updated.right()
    }
}
