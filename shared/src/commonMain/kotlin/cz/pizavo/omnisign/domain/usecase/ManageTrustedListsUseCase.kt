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
 * A change, a change of a draft included, is built on the configuration [ConfigRepository.loadConfig] reads, so
 * when the stored one cannot be read, nothing is saved and the read's error is returned.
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
	suspend fun addTrustedList(tl: CustomTrustedListConfig, profileName: String? = null): OperationResult<Unit> {
		val current = configRepository.loadConfig().getOrElse { return it.left() }
		
		if (profileName != null) {
			val profile = current.profiles[profileName]
				?: return ConfigurationError.noProfileNamed(profileName).left()
			val existingValidation = profile.validation ?: ValidationConfig()
			val updatedValidation = existingValidation.copy(
				customTrustedLists = existingValidation.customTrustedLists.filter { it.name != tl.name } + tl
			)
			val newConfig = current.copy(
				profiles = current.profiles + (profileName to profile.copy(validation = updatedValidation))
			)
			
			return configRepository.saveConfig(newConfig)
		}
		
		val existing = current.global.validation.customTrustedLists
		val newConfig = current.copy(
			global = current.global.copy(
				validation = current.global.validation.copy(
					customTrustedLists = existing.filter { it.name != tl.name } + tl
				)
			)
		)
		
		return configRepository.saveConfig(newConfig)
	}
	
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
	suspend fun removeTrustedList(name: String, profileName: String? = null): OperationResult<Unit> {
		val current = configRepository.loadConfig().getOrElse { return it.left() }
		
		if (profileName != null) {
			val profile = current.profiles[profileName]
				?: return ConfigurationError.noProfileNamed(profileName).left()

			val existingValidation = profile.validation ?: ValidationConfig()

			if (existingValidation.customTrustedLists.none { it.name == name }) {
				return ConfigurationError.trustedListNotFoundInProfile(name, profileName).left()
			}
			
			val updatedValidation = existingValidation.copy(
				customTrustedLists = existingValidation.customTrustedLists.filter { it.name != name }
			).takeUnless { it == ValidationConfig() }
			val newConfig = current.copy(
				profiles = current.profiles + (profileName to profile.copy(validation = updatedValidation))
			)
			
			return configRepository.saveConfig(newConfig)
		}
		
		val existing = current.global.validation.customTrustedLists
		
		if (existing.none { it.name == name }) {
			return ConfigurationError.trustedListNotFound(name).left()
		}
		
		val newConfig = current.copy(
			global = current.global.copy(
				validation = current.global.validation.copy(
					customTrustedLists = existing.filter { it.name != name }
				)
			)
		)
		
		return configRepository.saveConfig(newConfig)
	}
	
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
	 * Create or replace a TL builder draft.
	 *
	 * @param draft The draft to store.
	 */
	suspend fun upsertDraft(draft: CustomTrustedListDraft): OperationResult<Unit> =
		configRepository.loadConfig().flatMap {
			configRepository.saveConfig(it.copy(tlDrafts = it.tlDrafts + (draft.name to draft)))
		}
	
	/**
	 * Retrieve a TL builder draft by name, from the configuration [ConfigRepository.loadConfig] reads, as a change
	 * of the draft builds on it.
	 *
	 * @param name Draft name.
	 * @return The [CustomTrustedListDraft], or an error if it is not found or the configuration cannot be read.
	 */
	suspend fun getDraft(name: String): OperationResult<CustomTrustedListDraft> =
		configRepository.loadConfig().flatMap { config ->
			config.tlDrafts[name]?.right()
				?: ConfigurationError.InvalidConfiguration(
					LocalizableText.Literal(
						"No TL draft named '$name' found. Create one first with: config tl build create $name"
					)
				).left()
		}
	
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
		configRepository.loadConfig().flatMap { config ->
			if (!config.tlDrafts.containsKey(name)) {
				return ConfigurationError.draftNotFound(name).left()
			}
			
			configRepository.saveConfig(config.copy(tlDrafts = config.tlDrafts - name))
		}
	
	/**
	 * Add or replace a [TrustServiceProviderDraft] inside an existing draft.
	 * If a TSP with the same [TrustServiceProviderDraft.name] already exists it is replaced, services included, in its
	 * place among the draft's providers; a new one is added after them.
	 *
	 * @param draftName Name of the parent draft.
	 * @param tsp The TSP to add or replace.
	 */
	suspend fun upsertTsp(draftName: String, tsp: TrustServiceProviderDraft): OperationResult<Unit> =
		getDraft(draftName).fold(
			ifLeft = { it.left() },
			ifRight = { draft ->
				val providers = draft.trustServiceProviders
				val index = providers.indexOfFirst { it.name == tsp.name }
				val others = providers.filter { it.name != tsp.name }
				val updated = if (index < 0) others + tsp else others.take(index) + tsp + others.drop(index)
				upsertDraft(draft.copy(trustServiceProviders = updated))
			}
		)
	
	/**
	 * Remove a TSP (and all its services) from a draft.
	 *
	 * @param draftName Name of the parent draft.
	 * @param tspName Name of the TSP to remove.
	 */
	suspend fun removeTsp(draftName: String, tspName: String): OperationResult<Unit> =
		getDraft(draftName).fold(
			ifLeft = { it.left() },
			ifRight = { draft ->
				if (draft.trustServiceProviders.none { it.name == tspName }) {
					return ConfigurationError.tspNotFound(tspName, draftName).left()
				}

				upsertDraft(
					draft.copy(
						trustServiceProviders = draft.trustServiceProviders.filter { it.name != tspName }
					))
			}
		)
	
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
		getDraft(draftName).fold(
			ifLeft = { it.left() },
			ifRight = { draft ->
				val tsp = draft.trustServiceProviders.find { it.name == tspName }
					?: return ConfigurationError.tspNotFound(tspName, draftName).left()

				tsp
					.run {
						val (replaced, others) = services.partition { it.name == service.name }
						others + service.copy(statusStart = replaced.firstOrNull()?.statusStart)
					}
					.let {
						draft.trustServiceProviders.map { t ->
							if (t.name == tspName) t.copy(services = it) else t
						}
					}.let { upsertDraft(draft.copy(trustServiceProviders = it)) }
			}
		)
	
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
		getDraft(draftName).fold(
			ifLeft = { it.left() },
			ifRight = { draft -> removeServiceFromDraft(draft, tspName, serviceName) }
		)
	
	/**
	 * Save [draft] without the service [serviceName] of its provider [tspName]. Fails when the draft has no such
	 * provider or the provider no such service.
	 */
	private suspend fun removeServiceFromDraft(
		draft: CustomTrustedListDraft,
		tspName: String,
		serviceName: String
	): OperationResult<Unit> {
		val tsp = draft.trustServiceProviders.find { it.name == tspName }
			?: return ConfigurationError.tspNotFound(tspName, draft.name).left()

		if (tsp.services.none { it.name == serviceName }) {
			return ConfigurationError.serviceNotFound(serviceName, tspName).left()
		}

		return draft.trustServiceProviders.map { t ->
			if (t.name == tspName) t.copy(services = t.services.filter { it.name != serviceName }) else t
		}.let { upsertDraft(draft.copy(trustServiceProviders = it)) }
	}
	
}
