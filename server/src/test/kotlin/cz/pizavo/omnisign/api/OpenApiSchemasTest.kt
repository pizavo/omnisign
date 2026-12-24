package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.api.model.requests.ExchangeCodeRequest
import cz.pizavo.omnisign.api.model.requests.RefreshTokenRequest
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.api.model.responses.CapabilitiesResponse
import cz.pizavo.omnisign.api.model.responses.CreditsResponse
import cz.pizavo.omnisign.api.model.responses.GlobalConfigResponse
import cz.pizavo.omnisign.api.model.responses.HealthResponse
import cz.pizavo.omnisign.api.model.responses.LoginOptionsResponse
import cz.pizavo.omnisign.api.model.responses.ProfileConfigResponse
import cz.pizavo.omnisign.api.model.responses.ResolvedConfigResponse
import cz.pizavo.omnisign.api.model.responses.SessionResponse
import cz.pizavo.omnisign.api.model.responses.SigningResultMeta
import cz.pizavo.omnisign.api.model.responses.TimestampResultMeta
import cz.pizavo.omnisign.api.model.responses.TimestampServerSummary
import cz.pizavo.omnisign.api.model.responses.TokenResponse
import cz.pizavo.omnisign.api.model.responses.TrustedCertificateResponse
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.data.serializer.configYamlMapperBuilder
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateRef
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.DocumentTimestampInfo
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.signature.CertificateDetailSection
import cz.pizavo.omnisign.domain.model.signature.CertificateField
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.signature.CertificateTrustSource
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.RevocationInfo
import cz.pizavo.omnisign.domain.model.validation.SignatureTrustTier
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.LockedTokenInfo
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning
import cz.pizavo.omnisign.legal.ThirdPartyComponent
import cz.pizavo.omnisign.plugins.serverJson
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementDescriptors
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import tools.jackson.databind.JsonNode
import java.io.File
import kotlin.time.Instant

/**
 * Compares the schemas of `docs/static/openapi.yaml`, from which the API reference is generated, with the
 * classes the server writes and reads as JSON, so that a field added to one of them has to be described too.
 *
 * The schema of a class has to name each of its fields and no other, with the field's type and whether it can be
 * `null`, and to list as required exactly the fields that every answer carries. Those are read off what
 * [serverJson] writes for an instance that has a value for nothing but the fields without a default, so a field
 * the server leaves out while it is unset does not count, and its schema must not say that it can be `null`. A
 * schema that belongs to no class fails as well.
 */
@OptIn(ExperimentalSerializationApi::class)
class OpenApiSchemasTest : FunSpec({

	val schemas = configYamlMapperBuilder().build()
		.readTree(File(checkNotNull(System.getProperty("omnisign.test.openApiSpec"))))
		.path("components").path("schemas")

	/** The classes the server writes or reads as a JSON object, by the name of their schema. */
	val classes: Map<String, KSerializer<*>> = mapOf(
		"AlgorithmConstraintsConfig" to AlgorithmConstraintsConfig.serializer(),
		"AnnotatedWarning" to AnnotatedWarning.serializer(),
		"ApiError" to ApiError.serializer(),
		"AvailableCertificateInfo" to AvailableCertificateInfo.serializer(),
		"CapabilitiesResponse" to CapabilitiesResponse.serializer(),
		"CertificateChainLink" to CertificateChainLink.serializer(),
		"CertificateDetailSection" to CertificateDetailSection.serializer(),
		"CertificateDiscoveryResponse" to CertificateDiscoveryResult.serializer(),
		"CertificateField" to CertificateField.serializer(),
		"CertificateInfo" to CertificateInfo.serializer(),
		"CreditsResponse" to CreditsResponse.serializer(),
		"CrlConfig" to CrlConfig.serializer(),
		"CustomTrustedListConfig" to CustomTrustedListConfig.serializer(),
		"DocumentTimestampInfo" to DocumentTimestampInfo.serializer(),
		"ExchangeCodeRequest" to ExchangeCodeRequest.serializer(),
		"GlobalConfigResponse" to GlobalConfigResponse.serializer(),
		"HealthResponse" to HealthResponse.serializer(),
		"LockedTokenInfo" to LockedTokenInfo.serializer(),
		"LoginOptionsResponse" to LoginOptionsResponse.serializer(),
		"OcspConfig" to OcspConfig.serializer(),
		"ProfileConfigResponse" to ProfileConfigResponse.serializer(),
		"ProviderInfo" to LoginOptionsResponse.ProviderInfo.serializer(),
		"RefreshTokenRequest" to RefreshTokenRequest.serializer(),
		"ResolvedConfigResponse" to ResolvedConfigResponse.serializer(),
		"RevocationInfo" to RevocationInfo.serializer(),
		"SessionResponse" to SessionResponse.serializer(),
		"SignatureValidationResult" to SignatureValidationResult.serializer(),
		"SigningResultMeta" to SigningResultMeta.serializer(),
		"ThirdPartyComponent" to ThirdPartyComponent.serializer(),
		"TimestampResultMeta" to TimestampResultMeta.serializer(),
		"TimestampServerSummary" to TimestampServerSummary.serializer(),
		"TimestampValidationResult" to TimestampValidationResult.serializer(),
		"TokenDiscoveryWarning" to TokenDiscoveryWarning.serializer(),
		"TokenResponse" to TokenResponse.serializer(),
		"TrustedCertificateRef" to TrustedCertificateRef.serializer(),
		"TrustedCertificateResponse" to TrustedCertificateResponse.serializer(),
		"ValidationConfig" to ValidationConfig.serializer(),
		"ValidationReport" to ValidationReport.serializer(),
	)

	/** The enumerations whose names the fields of [classes] hold, by the name of their schema. */
	val enumerations: Map<String, KSerializer<*>> = mapOf(
		"AlgorithmConstraintLevel" to serializer<AlgorithmConstraintLevel>(),
		"AllowedOperation" to serializer<AllowedOperation>(),
		"EncryptionAlgorithm" to serializer<EncryptionAlgorithm>(),
		"HashAlgorithm" to serializer<HashAlgorithm>(),
		"SignatureLevel" to serializer<SignatureLevel>(),
		"SignatureTrustTier" to serializer<SignatureTrustTier>(),
		"TrustedCertificateType" to serializer<TrustedCertificateType>(),
		"ValidationIndication" to serializer<ValidationIndication>(),
		"ValidationPolicyType" to serializer<ValidationPolicyType>(),
		"ValidationResult" to serializer<ValidationResult>(),
	)

	/** The types that take one of several forms, which their `type` field tells apart, by the name of their schema. */
	val unions: Map<String, KSerializer<*>> = mapOf(
		"CertificateTrustSource" to CertificateTrustSource.serializer(),
		"LocalizableText" to LocalizableText.serializer(),
	)

	/** The fields that are text in their class but always hold a name of an enumeration, which their schema says. */
	val namesOfEnumerations = mapOf(
		"CapabilitiesResponse" to mapOf("allowedOperations" to "list of AllowedOperation"),
		"TimestampResultMeta" to mapOf("newLevel" to "SignatureLevel"),
	)

	val schemaNames = (classes + enumerations + unions).entries
		.associate { (name, serializer) -> serializer.descriptor.serialName to name }
	val instantName = serializer<Instant>().descriptor.serialName

	/** What a value of [type] is on the wire: a JSON type or the name of its schema, with a `?` if it can be `null`. */
	fun writtenType(type: SerialDescriptor): String {
		val name = type.serialName.removeSuffix("?")
		val written = when (type.kind) {
			StructureKind.LIST -> "list of ${writtenType(type.getElementDescriptor(0))}"
			StructureKind.MAP -> {
				val key = type.getElementDescriptor(0)
				val keys = if (key.kind == SerialKind.ENUM) " by ${key.elementNames.joinToString()}" else ""
				"map of ${writtenType(type.getElementDescriptor(1))}$keys"
			}
			PrimitiveKind.STRING -> if (name == instantName) "date-time" else "string"
			PrimitiveKind.BOOLEAN -> "boolean"
			PrimitiveKind.LONG -> "int64"
			PrimitiveKind.INT, PrimitiveKind.BYTE -> "integer"
			else -> schemaNames[name] ?: "$name, which has no schema"
		}
		return if (type.isNullable) "$written?" else written
	}

	/** The type [schema] gives a value, in the words of [writtenType]. */
	fun declaredType(schema: JsonNode): String {
		if (schema.has("\$ref")) return schema.path("\$ref").stringValue().substringAfterLast('/')
		if (schema.has("allOf")) return declaredType(schema.path("allOf").values().single())
		if (schema.has("oneOf")) {
			val (none, some) = schema.path("oneOf").values().partition { it.path("type").stringValue("") == "null" }
			return declaredType(some.single()) + "?".repeat(none.size)
		}
		val types = schema.path("type").let { type ->
			if (type.isArray) type.values().map { it.stringValue() } else listOf(type.stringValue("nothing"))
		}
		val format = schema.path("format").stringValue("")
		val declared = when (val type = types.single { it != "null" }) {
			"array" -> "list of ${declaredType(schema.path("items"))}"
			"object" -> {
				val keys = schema.path("propertyNames").path("enum").values().joinToString { it.stringValue() }
				"map of ${declaredType(schema.path("additionalProperties"))}${if (keys.isEmpty()) "" else " by $keys"}"
			}
			else -> if (format == "date-time" || format == "int64") format else type
		}
		return if ("null" in types) "$declared?" else declared
	}

	/** The fields of the class [type] describes, with the type of each. */
	fun writtenFields(type: SerialDescriptor): Map<String, String> =
		type.elementNames.zip(type.elementDescriptors.map(::writtenType)).toMap()

	/** The properties of the object [schema], with the type of each. */
	fun declaredFields(schema: JsonNode): Map<String, String> =
		schema.path("properties").properties().associate { (name, property) -> name to declaredType(property) }

	/** The properties [schema] says are always there. */
	fun requiredFields(schema: JsonNode): List<String> = schema.path("required").values().map { it.stringValue() }

	/** The least JSON that is read as a value of [type]: of an object, only the fields without a default. */
	fun least(type: SerialDescriptor): JsonElement = when {
		type.isNullable -> JsonNull
		type.serialName == LocalizableText.serializer().descriptor.serialName ->
			serverJson.encodeToJsonElement(LocalizableText.serializer(), LocalizableText.Literal(""))
		type.serialName == instantName -> JsonPrimitive("2026-01-01T00:00:00Z")
		else -> when (type.kind) {
			StructureKind.LIST -> JsonArray(emptyList())
			StructureKind.MAP -> JsonObject(emptyMap())
			SerialKind.ENUM -> JsonPrimitive(type.getElementName(0))
			PrimitiveKind.STRING -> JsonPrimitive("")
			PrimitiveKind.BOOLEAN -> JsonPrimitive(false)
			PrimitiveKind.INT, PrimitiveKind.LONG -> JsonPrimitive(0)
			else -> JsonObject(
				(0 until type.elementsCount).filterNot(type::isElementOptional)
					.associate { type.getElementName(it) to least(type.getElementDescriptor(it)) },
			)
		}
	}

	/** The fields that are there whatever an instance holds, as [serverJson] writes the least instance. */
	fun <T> alwaysWritten(serializer: KSerializer<T>): Set<String> {
		val instance = serverJson.decodeFromJsonElement(serializer, least(serializer.descriptor))
		return serverJson.encodeToJsonElement(serializer, instance).jsonObject.keys
	}

	/** The forms the union [name] takes in its schema, by the value that their `type` field holds. */
	fun declaredForms(name: String): Map<String, JsonNode> = schemas.path(name).path("oneOf").values()
		.associateBy { it.path("properties").path("type").path("enum").values().single().stringValue() }

	test("every schema belongs to a class the server writes or reads") {
		schemas.propertyNames() shouldContainExactlyInAnyOrder classes.keys + enumerations.keys + unions.keys
	}

	classes.forEach { (name, serializer) ->
		test("$name is described with the fields its class has") {
			val always = alwaysWritten(serializer)
			val named = namesOfEnumerations[name].orEmpty()
			val written = writtenFields(serializer.descriptor).mapValues { (field, type) ->
				named[field] ?: if (field in always) type else type.removeSuffix("?")
			}

			assertSoftly {
				declaredFields(schemas.path(name)) shouldBe written
				requiredFields(schemas.path(name)) shouldContainExactlyInAnyOrder always
			}
		}
	}

	test("the level in SigningResultMeta is a level a signature can reach, or the word for one that is not known") {
		schemas.path("SigningResultMeta").path("properties").path("signatureLevel").path("enum").values()
			.map { it.stringValue() } shouldContainExactlyInAnyOrder
			SignatureLevel.entries.map { it.name } + SigningResult.UNKNOWN_LEVEL
	}

	enumerations.forEach { (name, serializer) ->
		test("$name is described with the names the enumeration has") {
			schemas.path(name).path("enum").values().map { it.stringValue() } shouldContainExactlyInAnyOrder
				serializer.descriptor.elementNames.toList()
		}
	}

	test("CertificateTrustSource is described in each of its forms") {
		val forms = CertificateTrustSource.serializer().descriptor.getElementDescriptor(1).elementDescriptors
		val declared = declaredForms("CertificateTrustSource")

		declared.mapValues { (_, schema) -> declaredFields(schema) } shouldBe
			forms.associate { it.serialName to mapOf("type" to "string") + writtenFields(it) }
		declared.values.forEach { requiredFields(it) shouldContainExactlyInAnyOrder declaredFields(it).keys }
	}

	test("LocalizableText is described in each of its forms") {
		val fields = writtenFields(LocalizableText.serializer().descriptor)
		val written = listOf(LocalizableText.of(MessageKey.TRUST_SOURCE_GLOBAL_STORE), LocalizableText.Literal(""))
			.map { serverJson.encodeToJsonElement(LocalizableText.serializer(), it).jsonObject }
			.associate { it.getValue("type").jsonPrimitive.content to it.keys }
		val declared = declaredForms("LocalizableText")

		declared.mapValues { (_, schema) -> declaredFields(schema) } shouldBe
			written.mapValues { (_, names) -> fields.filterKeys { it in names } }
		declared.mapValues { (_, schema) -> requiredFields(schema).toSet() } shouldBe written
	}
})
