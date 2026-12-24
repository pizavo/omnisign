package cz.pizavo.omnisign.domain.repository

import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.config.AppConfig

/**
 * Repository for configuration management.
 */
interface ConfigRepository {
    /**
     * Load application configuration, to show it or for a change to build on.
     *
     * Fails when the stored configuration cannot be read, and when there is none and none can be
     * created: the defaults may then stand in for one that is only out of reach. A caller that changes
     * the configuration and saves it stops then and saves nothing.
     *
     * @return Configuration or error
     */
    suspend fun loadConfig(): OperationResult<AppConfig>
    
    /**
     * Save application configuration.
     *
     * Stored configuration that cannot be read is never replaced: it may hold settings that
     * [config] lacks, so the save fails instead and leaves it as it is. One that can be read is
     * replaced, so [config] has to be built on what [loadConfig] returned, never on what
     * [getCurrentConfig] falls back to.
     *
     * @param config Configuration to save, built on the one [loadConfig] returned
     * @return Success or error
     */
    suspend fun saveConfig(config: AppConfig): OperationResult<Unit>

    /**
     * Get the current configuration for an operation to run with.
     *
     * Does not fail: when the stored configuration cannot be read, a configuration read or saved
     * earlier is returned, or the defaults when there is none, so that operations still run, as they
     * do for an account without a home directory to store one in. A change and an export are never
     * built on that fallback, but on [loadConfig]: the stored configuration may be out of reach for a
     * moment only, and [saveConfig], or an import of the export, would then replace it with the
     * fallback.
     *
     * @return Current configuration
     */
    suspend fun getCurrentConfig(): AppConfig

    /**
     * Update the active-profile selection.
     *
     * Splits out of [saveConfig] because the implementations persist the selection in
     * different places: the JVM `FileConfigRepository` writes it to the on-disk
     * [AppConfig.activeProfile] alongside the rest of the configuration, while the web
     * `RemoteConfigRepository` writes it to a browser-side store and never round-trips
     * the selection to the server — the server is stateless for the active-profile
     * concern and only sees the selection on each individual operation request.
     *
     * Where the selection is kept in the stored configuration and that cannot be read, nothing is
     * saved and an error is returned.
     *
     * @param name The profile name to activate, or `null` to clear the active profile.
     * @return [Unit] on success, or an error when the underlying persistence fails. Web
     *   implementations are expected to succeed for any in-range [name]; the validity of
     *   the name against the server's current profile list is the caller's concern.
     */
    suspend fun setActiveProfile(name: String?): OperationResult<Unit>
}

