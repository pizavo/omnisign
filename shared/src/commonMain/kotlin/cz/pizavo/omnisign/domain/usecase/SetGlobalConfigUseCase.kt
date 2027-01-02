package cz.pizavo.omnisign.domain.usecase

import arrow.core.flatMap
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.disabledDefaultError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository

/**
 * Use case for updating the global (default) configuration, on its own or together with the settings
 * outside it that one form shows with it.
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
     * configuration cannot be read. Nothing is saved then. The global config is the one that is stored
     * when it is changed ([ConfigRepository.changeConfig]).
     *
     * @param update A transformation applied to the existing [GlobalConfig].
     * @return Unit on success or an error.
     */
    suspend operator fun invoke(update: GlobalConfig.() -> GlobalConfig): OperationResult<Unit> =
        changeAll { it.copy(global = it.global.update()) }.map { }

    /**
     * Apply [update] to the whole stored configuration and persist it, in a single change, under the
     * conditions of [invoke]. It is for a form that shows settings outside the global config too, such as
     * the renewal jobs, which then are saved with it or not at all.
     *
     * @param update Makes the new configuration from the one that is stored when it is changed.
     * @return The configuration as it was saved, or an error.
     */
    suspend fun changeAll(update: (AppConfig) -> AppConfig): OperationResult<AppConfig> =
        configRepository.changeConfig { accepted(update(it)) }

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
        checkAll { it.copy(global = it.global.update()) }

    /**
     * Whether [changeAll] refuses [update], found out without saving anything, as [check] does for
     * [invoke].
     */
    suspend fun checkAll(update: (AppConfig) -> AppConfig): OperationResult<Unit> =
        configRepository.loadConfig().flatMap { accepted(update(it)) }.map { }

    /** [updated], or the error that refuses it before anything is saved, as [invoke] describes. */
    private fun accepted(updated: AppConfig): OperationResult<AppConfig> =
        updated.global.disabledDefaultError()?.left() ?: updated.right()
}
