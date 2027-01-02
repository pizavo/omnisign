package cz.pizavo.omnisign.domain.repository

import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.config.AppConfig

/**
 * Repository for configuration management.
 *
 * The stored configuration may be shared with other OmniSign programs, which change it as well, so there is one way
 * to change it, [changeConfig], which builds the change on what is stored at that moment.
 */
interface ConfigRepository {
    /**
     * Load application configuration, to show it or export it.
     *
     * Fails when the stored configuration cannot be read, and when there is none and none can be
     * created: the defaults may then stand in for one that is only out of reach. Another program may
     * change the configuration as soon as it is read, so a change is not built on what this returned,
     * but made with [changeConfig].
     *
     * @return Configuration or error
     */
    suspend fun loadConfig(): OperationResult<AppConfig>
    
    /**
     * Change the stored configuration: read it as [loadConfig] does, have [change] make the new one from
     * it, and save that. No other change, by this program or another one, comes between the read and the
     * save, so none is undone by this one.
     *
     * Whatever decides whether the change may be made, such as whether a profile of some name exists, is
     * checked in [change], on the configuration it is given. Everybody else who changes the configuration
     * waits meanwhile, so [change] must not wait for a person or a network, such as for a password, a
     * keychain or a download. Nor may it call [changeConfig] or [setActiveProfile] itself: it would wait
     * for its own end, so that call throws an [IllegalStateException].
     *
     * Stored configuration that cannot be read is never replaced: it may hold settings that the new one
     * lacks.
     *
     * @param change Makes the new configuration from the stored one, or returns the error that refuses it
     * @return The configuration that was saved, or the error of the read, of [change] or of the save,
     *   after which the stored configuration is as it was
     */
    suspend fun changeConfig(change: suspend (AppConfig) -> OperationResult<AppConfig>): OperationResult<AppConfig>

    /**
     * Get the current configuration for an operation to run with.
     *
     * Does not fail: when the stored configuration cannot be read, a configuration read or saved
     * earlier is returned, or the defaults when there is none, so that operations still run, as they
     * do for an account without a home directory to store one in. An export is never built on that
     * fallback, but on [loadConfig]: the stored configuration may be out of reach for a moment only, and
     * an import of the export would then replace it with the fallback.
     *
     * @return Current configuration
     */
    suspend fun getCurrentConfig(): AppConfig

    /**
     * Update the active-profile selection.
     *
     * Splits out of [changeConfig] because the implementations persist the selection in
     * different places: the JVM `FileConfigRepository` writes it to the on-disk
     * [AppConfig.activeProfile] alongside the rest of the configuration, while the web
     * `RemoteConfigRepository` writes it to a browser-side store and never round-trips
     * the selection to the server — the server is stateless for the active-profile
     * concern and only sees the selection on each individual operation request.
     *
     * Where the selection is kept in the stored configuration, it is changed as [changeConfig] changes
     * it, and a name that no stored profile has by then is refused.
     *
     * @param name The profile name to activate, or `null` to clear the active profile.
     * @return [Unit] on success, or an error when the underlying persistence fails. Web
     *   implementations are expected to succeed for any in-range [name]; the validity of
     *   the name against the server's current profile list is the caller's concern.
     */
    suspend fun setActiveProfile(name: String?): OperationResult<Unit>
}

