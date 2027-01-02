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
     * All of this is decided and done in one change of the configuration ([ConfigRepository.changeConfig]),
     * on the profiles that are stored at that moment and that nobody else changes meanwhile, so the scope of
     * a profile that another program has just created never looks orphaned. When the stored configuration
     * cannot be read, nothing is dropped or saved, and the read's error is returned.
     *
     * @param profile The profile to add or replace.
     * @return Unit on success or an error.
     */
    suspend fun upsert(profile: ProfileConfig): OperationResult<Unit> {
        profile.disabledOverrideError()?.let { return it.left() }
        return configRepository.changeConfig { withProfile(profile, it) }.map { }
    }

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
    suspend fun checkUpsert(profile: ProfileConfig): OperationResult<Unit> {
        profile.disabledOverrideError()?.let { return it.left() }
        return configRepository.loadConfig().flatMap { acceptName(profile.name, it) }
    }

    /**
     * Save a profile that [make] works out from the stored configuration: [upsert] with what [make] returns for
     * the configuration as it is stored at that moment, in the same change of it. A form that was open while
     * another program could change the profile saves through this, so that it puts what the user changed onto the
     * profile as it is stored rather than replace it with the one it was opened with. Unlike [edit], it also saves
     * a profile that is stored no longer.
     *
     * @param make Makes the profile from the stored configuration. It must wait for no person and no network, as
     *   [ConfigRepository.changeConfig] describes.
     * @return The saved profile, or an error, such as the one for a profile that [upsert] refuses.
     */
    suspend fun upsertFrom(make: suspend (AppConfig) -> ProfileConfig): OperationResult<ProfileConfig> {
        lateinit var profile: ProfileConfig
        return configRepository.changeConfig { current ->
            profile = make(current)
            profile.disabledOverrideError()?.left() ?: withProfile(profile, current)
        }.map { profile }
    }

    /**
     * Whether [upsertFrom] refuses what [make] works out from the configuration as it is stored now, found out
     * without dropping or saving anything, as [checkUpsert] does for [upsert].
     *
     * @param make Makes the profile from the stored configuration.
     * @return Unit when nothing known now stands in the way, or the error [upsertFrom] would return.
     */
    suspend fun checkUpsertFrom(make: suspend (AppConfig) -> ProfileConfig): OperationResult<Unit> =
        configRepository.loadConfig().flatMap { current ->
            val profile = make(current)
            profile.disabledOverrideError()?.left() ?: acceptName(profile.name, current)
        }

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
        profile.disabledOverrideError()?.let { return it.left() }
        return configRepository.changeConfig { current ->
            if (profile.name in current.profiles.ownedProfileScopeNames()) {
                ConfigurationError.profileExists(profile.name).left()
            } else {
                withProfile(profile, current)
            }
        }.map { }
    }

    /**
     * Change a stored profile: have [edit] make the new profile from the one that is stored at that moment,
     * and save it as [upsert] does, in one change of the configuration. A setting that another program changes
     * in the profile at the same time is thus kept, where [upsert] would replace it with that of a profile read
     * earlier.
     *
     * @param name The name of the profile to edit.
     * @param edit Makes the new profile from the stored one. It must wait for no person and no network, as
     *   [ConfigRepository.changeConfig] describes.
     * @return Unit on success, or an error, such as the one for a profile that does not exist or that
     *   [upsert] refuses.
     */
    suspend fun edit(name: String, edit: suspend (ProfileConfig) -> ProfileConfig): OperationResult<Unit> =
        configRepository.changeConfig { current ->
            val stored = current.profiles[name]
                ?: return@changeConfig ConfigurationError.profileNotFound(name).left()
            val edited = edit(stored)
            edited.disabledOverrideError()?.left() ?: withProfile(edited, current)
        }.map { }

    /**
     * Refuse the name a profile is to be saved under in [current] when it is reserved.
     *
     * Reserved is the word standing for no profile, `none` in any case ([isProfileClearingWord]), for a
     * profile of a new name, since `config profile use` could never activate it. A stored profile that
     * already has such a name can still be replaced, so one saved before the name was refused keeps working.
     *
     * @param name The name of the profile.
     * @param current The stored configuration.
     */
    private fun acceptName(name: String, current: AppConfig): OperationResult<Unit> =
        if (isProfileClearingWord(name) && name !in current.profiles.ownedProfileScopeNames()) {
            ConfigurationError.profileNameReserved(name).left()
        } else {
            Unit.right()
        }

    /**
     * [current] with [profile] under the profile's name. When no stored profile owns that name, every trust
     * scope no profile owns is dropped first, as [upsert] describes, and when that fails, so does this.
     *
     * @param profile The profile to save.
     * @param current The stored configuration that is being changed.
     * @return The configuration to save, or the error that refuses the profile.
     */
    private suspend fun withProfile(profile: ProfileConfig, current: AppConfig): OperationResult<AppConfig> {
        acceptName(profile.name, current).getOrElse { return it.left() }
        val owned = current.profiles.ownedProfileScopeNames()
        if (profile.name !in owned) {
            trustStore.clearOrphanedProfileScopes(owned).getOrElse { return it.left() }
        }
        return current.copy(profiles = current.profiles + (profile.name to profile)).right()
    }

    /**
     * Remove a profile by name, together with its directly trusted certificates.
     *
     * Once the configuration without the profile is saved, every trust scope no profile owns is dropped,
     * the removed profile's among them, as [clearOrphanedProfileScopes] describes. By then another program
     * may have created a profile, so the profiles are read again for that. When it fails, the profile stays
     * removed and the error is returned; the scope is dropped when a profile is next created.
     *
     * When the stored configuration cannot be read, nothing is saved or dropped, and the read's error is
     * returned.
     *
     * @param name The profile name to remove.
     * @return Unit on success or an error if the profile does not exist.
     */
    suspend fun remove(name: String): OperationResult<Unit> =
        configRepository.changeConfig { current ->
            if (!current.profiles.containsKey(name)) {
                return@changeConfig ConfigurationError.profileNotFound(name).left()
            }
            current.copy(
                profiles = current.profiles - name,
                activeProfile = if (current.activeProfile == name) null else current.activeProfile
            ).right()
        }.flatMap {
            trustStore.clearOrphanedProfileScopes {
                configRepository.loadConfig().map { it.profiles.ownedProfileScopeNames() }
            }
        }

    /**
     * Set the active profile.
     *
     * Delegates the actual persistence to [ConfigRepository.setActiveProfile] — on the JVM
     * that writes the new value into the on-disk [AppConfig.activeProfile], on the web target
     * that writes it to a browser-side store and never round-trips the selection through the
     * server.
     *
     * The stored profiles are read with [ConfigRepository.loadConfig], so when the stored configuration
     * cannot be read, nothing is saved and the read's error is returned.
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

