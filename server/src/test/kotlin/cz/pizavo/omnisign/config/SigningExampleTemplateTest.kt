package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import tools.jackson.databind.JsonNode
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.KType
import kotlin.reflect.full.primaryConstructor

/**
 * Checks `signing.example.yml`, the template of `signing.yml`, against the classes a policy is bound to, so
 * that a field added to one of them has to be added to the template too.
 *
 * The template promises to show every field, most of them in a comment. The spec switches the commented entries
 * on, binds the result with the loader's own strict mapper, which refuses an entry that is no field or holds a
 * value its field does not take, and then looks for every field of the policy in it. A class that several
 * fields hold, as a profile's `validation` is of the class the global one is, has to be shown in full once.
 *
 * It also checks what the template's header says of the entries that are not in a comment.
 */
class SigningExampleTemplateTest : FunSpec({

	val template = checkNotNull(SigningExampleTemplateTest::class.java.getResource("/signing.example.yml")) {
		"signing.example.yml not found on the test classpath"
	}.readText().replace("\r\n", "\n")

	/** What the template says before its first entry, prose throughout. */
	val header = template.substringBefore("\nglobal:")

	/** The fields the loader refuses in `signing.yml`, which the template therefore leaves out. */
	val refused = setOf(GlobalConfig::class to "proxy", TimestampServerConfig::class to "credentialKey")

	/** The name `signing.yml` gives the field [parameter], which only the TSA password has of its own. */
	fun nameOf(parameter: KParameter): String =
		if (parameter.name == "runtimePassword") "password" else checkNotNull(parameter.name)

	/** The fields of [type] that `signing.yml` takes. */
	fun fieldsOf(type: KClass<*>): List<KParameter> =
		checkNotNull(type.primaryConstructor).parameters.filterNot { type to it.name in refused }

	/** The configuration class whose fields a value of [type] holds, alone or as the items of a list, or `null`. */
	fun blockOf(type: KType): KClass<*>? {
		val classifier = type.classifier as? KClass<*> ?: return null
		if (classifier == List::class) return type.arguments.single().type?.let(::blockOf)
		val name = classifier.qualifiedName.orEmpty()
		return classifier.takeIf { it.isData && (".omnisign.config." in name || ".domain.model.config." in name) }
	}

	val commentedLine = Regex("""( *)# ?(.*)""")
	val entry = Regex(""" *(?:- )?[a-z]\w*:(?: .*)?""")
	val listItem = Regex(""" *- [\w./-]+""")
	val algorithmDate = Regex(""" *"?[\w:-]+"?: "\d{4}-\d{2}-\d{2}"""")

	/**
	 * Whether [text], the content of a comment, is an entry of the policy rather than prose. The name of an entry
	 * starts with a small letter, whether the policy has such a field or not, and a word such as `Note:` does not.
	 */
	fun isEntry(text: String): Boolean =
		entry.matches(text) || listItem.matches(text) || algorithmDate.matches(text)

	/** [line] without the comment signs it starts with, of which a line within a commented block has two. */
	fun uncommented(line: String): String =
		commentedLine.matchEntire(line)?.destructured?.let { (indent, text) -> uncommented(indent + text) } ?: line

	/** The template below its header, with the comment signs taken off every commented entry, as a tree. */
	fun templateWithEveryEntry(): JsonNode = SigningConfigLoader.yamlMapper.readTree(
		template.removePrefix(header).lines().joinToString("\n") { line ->
			uncommented(line).takeIf(::isEntry) ?: line
		},
	)

	/**
	 * The paths of the fields of [type] that none of [shown] has, and of those of every configuration class
	 * below it that [seen] lacks. [path] is where [shown] stands, and [seen] gains each class that was looked at.
	 */
	fun missing(
		type: KClass<*>,
		shown: List<JsonNode>,
		path: String = "",
		seen: MutableSet<KClass<*>> = mutableSetOf(type),
	): List<String> = fieldsOf(type).flatMap { field ->
		val name = nameOf(field)
		val values = shown.mapNotNull { it.get(name) }
		val block = blockOf(field.type)
		when {
			values.isEmpty() -> listOf(path + name)
			block != null && seen.add(block) ->
				missing(block, values.flatMap { if (it.isArray) it.toList() else listOf(it) }, "$path$name.", seen)
			else -> emptyList()
		}
	}

	test("every commented entry of the template is one the policy takes") {
		val config = SigningConfigLoader.yamlMapper.treeToValue(templateWithEveryEntry(), SigningConfig::class.java)

		config.global.timestampServer.shouldNotBeNull().url shouldBe "https://tsa.example.org/tsr"
		config.profiles.files shouldBe listOf("profiles/archival-lta.yml")
		refused.flatMap { (_, name) -> templateWithEveryEntry().findValues(name) }.shouldBeEmpty()
	}

	test("the template shows every field of the policy, as its header promises") {
		template shouldContain "# Every field is shown below."

		missing(SigningConfig::class, listOf(templateWithEveryEntry())).shouldBeEmpty()
	}

	test("the entries that are not commented are the built-in defaults, but for those the header names") {
		val file = tempfile("signing", ".yml").apply { writeText(template) }

		val config = SigningConfigLoader { null }.load(file.absolutePath)

		config.global shouldBe GlobalConfig(
			disabledHashAlgorithms = setOf(HashAlgorithm.RIPEMD160, HashAlgorithm.WHIRLPOOL),
			validation = ValidationConfig(
				policyType = ValidationPolicyType.DEFAULT_ETSI,
				checkRevocation = true,
				useEuLotl = true,
			),
		)
		header shouldContain "disabledHashAlgorithms, noted at"
		config.profiles.keys.forEach { name -> header shouldContain "`$name`" }
	}
})
