package cz.pizavo.omnisign.domain.usecase

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.disabledOverrideError
import cz.pizavo.omnisign.domain.model.config.isProfileClearingWord
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.repository.clearOrphanedProfileScopes
import cz.pizavo.omnisign.domain.repository.ownedProfileScopeNames
import arrow.core.flatMap
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right

/**
 * Use case for managing named configuration profiles.
 *
 * A profile's directly trusted certificates live in the [TrustStore] under a scope keyed by the profile's
 * name alone, so this use case keeps the two in step: removing a profile drops its scope, and creating one
 * first drops every scope no profile owns, so a new profile never starts out trusting what an earlier
 * profile of the same name was trusting.
 *
 * @param configRepository Store of the configuration the profiles belong to.
 * @param trustStore Store of the profiles' directly trusted certificates.
 */
class ManageProfileUseCase(
    private val configRepository: ConfigRepository,
    private val trustStore: TrustStore,
) {
    /**
     * Upsert a profile by name.
     *
     * Returns an error when [profile] disables its own [ProfileConfig.hashAlgorithm] or
     * [ProfileConfig.encryptionAlgorithm] override, since that would make every resolution
     * using the profile fail immediately, as [disabledOverrideError] describes.
     *
     * Before a profile of a new name is saved, every trust scope no profile owns is dropped, as
     * [clearOrphanedProfileScopes] describes, so the new profile does not inherit the certificates of a
     * removed profile of that name. When that fails, nothing is saved.
     *
     * A profile of a new name that is `none` in any case ([isProfileClearingWord]), the word `config profile
     * use` reads as clearing the active profile, is refused with [ConfigurationError.profileNameReserved] and
     * nothing is saved. A stored profile of such a name, saved before the name was refused, can still be
     * replaced.
     *
     * Which profiles exist is read with [ConfigRepository.loadConfig], which fails when the stored
     * configuration cannot be read. [ConfigRepository.getCurrentConfig] would fall back on the configuration
     * last read, or on the defaults, with no profiles, when none was read, as in a fresh CLI process, and
     * every stored profile's scope would then look orphaned. When the read fails, nothing is dropped or
     * saved, and its error is returned.
     *
     * @param profile The profile to add or replace.
     * @return Unit on success or an error.
     */
    suspend fun upsert(profile: ProfileConfig): OperationResult<Unit> =
        configFor(profile).flatMap { save(profile, it) }

    /**
     * Whether [upsert] refuses [profile] for its algorithms or its name, or because the stored configuration
     * cannot be read, found out without dropping or saving anything.
     *
     * A caller that stores something for the profile before the profile is saved, such as a password in the
     * credential store, asks this first, so that a profile that is refused leaves nothing behind.
     *
     * @param profile The profile to add or replace.
     * @return Unit when nothing known now stands in the way, or the error [upsert] would return.
     */
    suspend fun checkUpsert(profile: ProfileConfig): OperationResult<Unit> =
        configFor(profile).map { }

    /**
     * Create a profile, refusing a name a stored profile already has.
     *
     * Behaves as [upsert] does for a name no stored profile owns. When a stored profile owns the name of
     * [profile], as its key or as its [ProfileConfig.name] ([ownedProfileScopeNames]), nothing is dropped or
     * saved and [ConfigurationError.profileExists] is returned, so creating a profile never replaces a stored
     * one, and every setting it holds, with a new one. [upsert] is the way to replace a profile on purpose.
     *
     * @param profile The profile to create.
     * @return Unit on success, or an error, such as the one naming a stored profile that has the name.
     */
    suspend fun create(profile: ProfileConfig): OperationResult<Unit> {
        val current = configFor(profile).getOrElse { return it.left() }
        if (profile.name in current.profiles.ownedProfileScopeNames()) {
            return ConfigurationError.profileExists(profile.name).left()
        }
        return save(profile, current)
    }

    /**
     * The stored configuration that [profile] is to be saved into, or the error that refuses the profile
     * before anything is dropped or saved: one of its own algorithms is disabled ([disabledOverrideError]),
     * the configuration cannot be read ([ConfigRepository.loadConfig]), or its name is reserved.
     *
     * Reserved is the word standing for no profile, `none` in any case ([isProfileClearingWord]), for a
     * profile of a new name, since `config profile use` could never activate it. A stored profile that
     * already has such a name can still be replaced, so one saved before the name was refused keeps working.
     *
     * @param profile The profile to save.
     */
    private suspend fun configFor(profile: ProfileConfig): OperationResult<AppConfig> {
        profile.disabledOverrideError()?.let { return it.left() }
        val current = configRepository.loadConfig().getOrElse { return it.left() }
        if (isProfileClearingWord(profile.name) && profile.name !in current.profiles.ownedProfileScopeNames()) {
            return ConfigurationError.profileNameReserved(profile.name).left()
        }
        return current.right()
    }

    /**
     * Save [profile] into [current] under the profile's name. When no stored profile owns that name, every
     * trust scope no profile owns is dropped first, as [upsert] describes, and when that fails, nothing is
     * saved.
     *
     * @param profile The profile to save.
     * @param current The stored configuration, as [configFor] has just read it for the profile.
     * @return Unit on success or an error.
     */
    private suspend fun save(profile: ProfileConfig, current: AppConfig): OperationResult<Unit> {
        val owned = current.profiles.ownedProfileScopeNames()
        if (profile.name !in owned) {
            trustStore.clearOrphanedProfileScopes(owned).getOrElse { return it.left() }
        }
        val updated = current.copy(profiles = current.profiles + (profile.name to profile))
        return configRepository.saveConfig(updated)
    }

    /**
     * Remove a profile by name, together with its directly trusted certificates.
     *
     * Once the configuration without the profile is saved, every trust scope no profile owns is dropped,
     * the removed profile's among them, as [clearOrphanedProfileScopes] describes. When that fails, the
     * profile stays removed and the error is returned; the scope is dropped when a profile is next created.
     *
     * The stored profiles are read with [ConfigRepository.loadConfig], as [upsert] reads them, so when the
     * stored configuration cannot be read, nothing is saved or dropped, and the read's error is returned.
     *
     * @param name The profile name to remove.
     * @return Unit on success or an error if the profile does not exist.
     */
    suspend fun remove(name: String): OperationResult<Unit> {
        val current = configRepository.loadConfig().getOrElse { return it.left() }
        if (!current.profiles.containsKey(name)) {
            return ConfigurationError.profileNotFound(name).left()
        }
        val updated = current.copy(
            profiles = current.profiles - name,
            activeProfile = if (current.activeProfile == name) null else current.activeProfile
        )
        return configRepository.saveConfig(updated)
            .flatMap { trustStore.clearOrphanedProfileScopes(updated.profiles.ownedProfileScopeNames()) }
    }

    /**
     * Set the active profile.
     *
     * Delegates the actual persistence to [ConfigRepository.setActiveProfile] — on the JVM
     * that writes the new value into the on-disk [AppConfig.activeProfile], on the web target
     * that writes it to a browser-side store and never round-trips the selection through the
     * server.
     *
     * The stored profiles are read with [ConfigRepository.loadConfig], as [upsert] reads them, so when the
     * stored configuration cannot be read, nothing is saved and the read's error is returned.
     *
     * @param name The profile name to activate, or null to clear the active profile.
     * @return Unit on success or an error if the named profile does not exist.
     */
    suspend fun setActive(name: String?): OperationResult<Unit> {
        val current = configRepository.loadConfig().getOrElse { return it.left() }
        if (name != null && !current.profiles.containsKey(name)) {
            return ConfigurationError.profileNotFound(name).left()
        }
        return configRepository.setActiveProfile(name)
    }

    /**
     * Retrieve a single profile by name.
     *
     * The profile is looked up in the configuration [ConfigRepository.loadConfig] reads, so when the stored
     * configuration cannot be read, the read's error is returned rather than a report that the profile does
     * not exist.
     *
     * @param name The profile name to look up.
     * @return The [ProfileConfig] on success or an error if the profile does not exist.
     */
    suspend fun get(name: String): OperationResult<ProfileConfig> {
        val current = configRepository.loadConfig().getOrElse { return it.left() }
        return current.profiles[name]?.right()
            ?: ConfigurationError.profileNotFound(name).left()
    }

    /**
     * List all available profiles.
     *
     * @return Map of profile name to [ProfileConfig], or an error if the configuration cannot be read.
     */
    suspend fun list(): OperationResult<Map<String, ProfileConfig>> =
        configRepository.loadConfig().map { it.profiles }
}

