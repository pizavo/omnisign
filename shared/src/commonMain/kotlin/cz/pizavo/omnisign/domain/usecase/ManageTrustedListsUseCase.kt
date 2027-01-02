package cz.pizavo.omnisign.domain.usecase

import arrow.core.flatMap
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.*
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.repository.ConfigRepository

/**
 * Use case for managing custom trusted list sources and in-progress TL builder drafts.
 *
 * Trusted list sources are scoped either to a named profile or to the global
 * [ValidationConfig], controlled by the optional `profileName` parameter on each
 * source-management method.  Builder drafts are stored at the top-level
 * [cz.pizavo.omnisign.domain.model.config.AppConfig.tlDrafts] map and are always global.
 *
 * A change, a change of a draft included, is made with [ConfigRepository.changeConfig], on the configuration that
 * is stored at that moment, so when the stored one cannot be read, nothing is saved and the read's error is
 * returned.
 */
class ManageTrustedListsUseCase(
	private val configRepository: ConfigRepository
) {
	/**
	 * Register a custom trusted list source.
	 *
	 * When [profileName] is given the entry is stored inside that profile's
	 * [ValidationConfig]; otherwise it is stored in the global [ValidationConfig].
	 * Replaces any existing entry with the same [CustomTrustedListConfig.name].
	 *
	 * @param tl The trusted list configuration to register.
	 * @param profileName Target profile name, or null for global scope.
	 */
	suspend fun addTrustedList(tl: CustomTrustedListConfig, profileName: String? = null): OperationResult<Unit> =
		configRepository.changeConfig { current ->
			if (profileName != null) {
				val profile = current.profiles[profileName]
					?: return@changeConfig ConfigurationError.noProfileNamed(profileName).left()
				val existingValidation = profile.validation ?: ValidationConfig()
				val updatedValidation = existingValidation.copy(
					customTrustedLists = existingValidation.customTrustedLists.filter { it.name != tl.name } + tl
				)
				return@changeConfig current.copy(
					profiles = current.profiles + (profileName to profile.copy(validation = updatedValidation))
				).right()
			}
			
			val existing = current.global.validation.customTrustedLists
			current.copy(
				global = current.global.copy(
					validation = current.global.validation.copy(
						customTrustedLists = existing.filter { it.name != tl.name } + tl
					)
				)
			).right()
		}.map { }
	
	/**
	 * Remove a registered trusted list source by name.
	 *
	 * When [profileName] is given the entry is removed from that profile's
	 * [ValidationConfig]; otherwise it is removed from the global [ValidationConfig].
	 * A profile's validation section left with nothing set is dropped, so the profile
	 * shows as inheriting every validation setting again.
	 *
	 * @param name Name of the trusted list to remove.
	 * @param profileName Target profile name, or null for global scope.
	 * @return Unit on success or an error if the name or profile is not found.
	 */
	suspend fun removeTrustedList(name: String, profileName: String? = null): OperationResult<Unit> =
		configRepository.changeConfig { current ->
			if (profileName != null) {
				val profile = current.profiles[profileName]
					?: return@changeConfig ConfigurationError.noProfileNamed(profileName).left()

				val existingValidation = profile.validation ?: ValidationConfig()

				if (existingValidation.customTrustedLists.none { it.name == name }) {
					return@changeConfig ConfigurationError.trustedListNotFoundInProfile(name, profileName).left()
				}
				
				val updatedValidation = existingValidation.copy(
					customTrustedLists = existingValidation.customTrustedLists.filter { it.name != name }
				).takeUnless { it == ValidationConfig() }
				return@changeConfig current.copy(
					profiles = current.profiles + (profileName to profile.copy(validation = updatedValidation))
				).right()
			}
			
			val existing = current.global.validation.customTrustedLists
			
			if (existing.none { it.name == name }) {
				return@changeConfig ConfigurationError.trustedListNotFound(name).left()
			}
			
			current.copy(
				global = current.global.copy(
					validation = current.global.validation.copy(
						customTrustedLists = existing.filter { it.name != name }
					)
				)
			).right()
		}.map { }
	
	/**
	 * Return all registered trusted list sources for the given scope.
	 *
	 * When [profileName] is given, returns only the TLs stored in that profile's
	 * [ValidationConfig]; otherwise returns the global list.
	 *
	 * @param profileName Target profile name, or null for global scope.
	 */
	suspend fun listTrustedLists(profileName: String? = null): OperationResult<List<CustomTrustedListConfig>> {
		val current = configRepository.loadConfig().getOrElse { return it.left() }
		
		if (profileName != null) {
			val profile = current.profiles[profileName]
				?: return ConfigurationError.noProfileNamed(profileName).left()

			return (profile.validation?.customTrustedLists ?: emptyList()).right()
		}
		
		return current.global.validation.customTrustedLists.right()
	}
	
	/**
	 * Store [draft] as a new TL builder draft, unless a draft of its name is stored by then, which stays as it is:
	 * another program may have created it since [getDraft] was asked.
	 *
	 * @return Whether [draft] was stored, or the error of the read or the save.
	 */
	suspend fun createDraft(draft: CustomTrustedListDraft): OperationResult<Boolean> {
		var created = false
		return configRepository.changeConfig { config ->
			created = draft.name !in config.tlDrafts
			(if (created) config.withDraft(draft) else config).right()
		}.map { created }
	}
	
	/**
	 * Keep when the status of each service of the stored draft named as [dated] began, as the list compiled from
	 * [dated] states it, so that every later list states the same start.
	 *
	 * Nothing else of the stored draft changes: another program may have changed the draft since it was read for
	 * the list. A service that is not the one the list was compiled with keeps the start it has, as the list says
	 * nothing of it.
	 *
	 * @param dated The draft as it was compiled, with the starts the list states.
	 * @return An error if no draft has that name any more.
	 */
	suspend fun keepStatusStarts(dated: CustomTrustedListDraft): OperationResult<Unit> =
		changeDraft(dated.name) { stored ->
			val providers = stored.trustServiceProviders.map { provider ->
				val compiled = dated.trustServiceProviders.find { it.name == provider.name }?.services.orEmpty()
				provider.copy(
					services = provider.services.map { service ->
						compiled.find { it.copy(statusStart = service.statusStart) == service } ?: service
					}
				)
			}
			stored.copy(trustServiceProviders = providers).right()
		}
	
	/**
	 * Retrieve a TL builder draft by name.
	 *
	 * @param name Draft name.
	 * @return The [CustomTrustedListDraft], or an error if it is not found or the configuration cannot be read.
	 */
	suspend fun getDraft(name: String): OperationResult<CustomTrustedListDraft> =
		configRepository.loadConfig().flatMap { it.draft(name) }
	
	/**
	 * The draft named [name] of this configuration, or the error that says how to create it.
	 */
	private fun AppConfig.draft(name: String): OperationResult<CustomTrustedListDraft> =
		tlDrafts[name]?.right()
			?: ConfigurationError.InvalidConfiguration(
				LocalizableText.Literal(
					"No TL draft named '$name' found. Create one first with: config tl build create $name"
				)
			).left()
	
	/**
	 * This configuration with [draft] under its name.
	 */
	private fun AppConfig.withDraft(draft: CustomTrustedListDraft): AppConfig =
		copy(tlDrafts = tlDrafts + (draft.name to draft))
	
	/**
	 * Have [change] make a new draft from the one stored under [name], or return the error that refuses the change,
	 * and store it, in one change of the configuration. Fails as [getDraft] does when there is no such draft.
	 */
	private suspend fun changeDraft(
		name: String,
		change: (CustomTrustedListDraft) -> OperationResult<CustomTrustedListDraft>,
	): OperationResult<Unit> =
		configRepository.changeConfig { config ->
			config.draft(name).flatMap(change).map { config.withDraft(it) }
		}.map { }
	
	/**
	 * List all stored TL builder drafts.
	 */
	suspend fun listDrafts(): OperationResult<Map<String, CustomTrustedListDraft>> =
		configRepository.loadConfig().map { it.tlDrafts }
	
	/**
	 * Delete a TL builder draft by name.
	 *
	 * @param name Draft name.
	 */
	suspend fun deleteDraft(name: String): OperationResult<Unit> =
		configRepository.changeConfig { config ->
			if (!config.tlDrafts.containsKey(name)) {
				ConfigurationError.draftNotFound(name).left()
			} else {
				config.copy(tlDrafts = config.tlDrafts - name).right()
			}
		}.map { }
	
	/**
	 * Add or replace a [TrustServiceProviderDraft] inside an existing draft.
	 * If a TSP with the same [TrustServiceProviderDraft.name] already exists it is replaced, services included, in its
	 * place among the draft's providers; a new one is added after them.
	 *
	 * @param draftName Name of the parent draft.
	 * @param tsp The TSP to add or replace.
	 */
	suspend fun upsertTsp(draftName: String, tsp: TrustServiceProviderDraft): OperationResult<Unit> =
		changeDraft(draftName) { draft ->
			val providers = draft.trustServiceProviders
			val index = providers.indexOfFirst { it.name == tsp.name }
			val others = providers.filter { it.name != tsp.name }
			val updated = if (index < 0) others + tsp else others.take(index) + tsp + others.drop(index)
			draft.copy(trustServiceProviders = updated).right()
		}
	
	/**
	 * Remove a TSP (and all its services) from a draft.
	 *
	 * @param draftName Name of the parent draft.
	 * @param tspName Name of the TSP to remove.
	 */
	suspend fun removeTsp(draftName: String, tspName: String): OperationResult<Unit> =
		changeDraft(draftName) { draft ->
			if (draft.trustServiceProviders.none { it.name == tspName }) {
				ConfigurationError.tspNotFound(tspName, draftName).left()
			} else {
				draft.copy(
					trustServiceProviders = draft.trustServiceProviders.filter { it.name != tspName }
				).right()
			}
		}
	
	/**
	 * Add or replace a [TrustServiceDraft] under a TSP inside a draft.
	 * If a service with the same [TrustServiceDraft.name] already exists it is replaced, and [service]
	 * takes over the start of its status, so that adding a service again does not move it. The start says
	 * itself which service and status it belongs to ([TrustServiceStatusStart]). A start that [service]
	 * brings along is dropped, as no list compiled from the draft has stated it.
	 *
	 * @param draftName Name of the parent draft.
	 * @param tspName Name of the parent TSP.
	 * @param service The service to add or replace.
	 */
	suspend fun upsertService(
		draftName: String,
		tspName: String,
		service: TrustServiceDraft
	): OperationResult<Unit> =
		changeDraft(draftName) { draft ->
			val tsp = draft.trustServiceProviders.find { it.name == tspName }
				?: return@changeDraft ConfigurationError.tspNotFound(tspName, draftName).left()

			tsp
				.run {
					val (replaced, others) = services.partition { it.name == service.name }
					others + service.copy(statusStart = replaced.firstOrNull()?.statusStart)
				}
				.let {
					draft.trustServiceProviders.map { t ->
						if (t.name == tspName) t.copy(services = it) else t
					}
				}.let { draft.copy(trustServiceProviders = it).right() }
		}
	
	/**
	 * Remove a service from a TSP inside a draft.
	 *
	 * @param draftName Name of the parent draft.
	 * @param tspName Name of the parent TSP.
	 * @param serviceName Name of the service to remove.
	 */
	suspend fun removeService(
		draftName: String,
		tspName: String,
		serviceName: String
	): OperationResult<Unit> =
		changeDraft(draftName) { draft ->
			val tsp = draft.trustServiceProviders.find { it.name == tspName }
				?: return@changeDraft ConfigurationError.tspNotFound(tspName, draftName).left()

			if (tsp.services.none { it.name == serviceName }) {
				return@changeDraft ConfigurationError.serviceNotFound(serviceName, tspName).left()
			}

			draft.trustServiceProviders.map { t ->
				if (t.name == tspName) t.copy(services = t.services.filter { it.name != serviceName }) else t
			}.let { draft.copy(trustServiceProviders = it).right() }
		}
	
}
