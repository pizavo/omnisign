package cz.pizavo.omnisign.packaging

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.ProcessingInstruction
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.Path
import kotlin.io.path.inputStream

/**
 * Verifies that the CLI's Windows installer refuses to install over a newer version of the CLI, while it still
 * replaces an older version and the same one.
 *
 * jpackage defines the WiX variable `JpAllowDowngrades` for every application installer, so an older MSI removed
 * a newer installed CLI as an upgrade removes an older one. `src/main/jpackage/win/overrides.wxi` undefines it,
 * which compiles `JpDisallowDowngrade` into `main.wxs`. The spec preprocesses `main.wxs` as WiX does, with the
 * variables jpackage passes, and decides what an installation does from the `Upgrade` table it yields the way
 * jpackage's `FindRelatedProductsEx` action matches installed versions against its rows. The `test` task passes
 * the path of `ui.wxf`, beside the other two files, as a system property.
 */
class WindowsInstallerDowngradeTest : FunSpec({

	/** The version the preprocessed installer carries, as jpackage passes it in `JpAppVersion`. */
	val installerVersion = "1.5.0"

	/**
	 * The variables jpackage defines for an application installer that matter to the upgrade logic, as
	 * `WinMsiBundler.createWixVars` in JDK 25 sets them.
	 */
	fun jpackageVariables(configDir: Path): MutableMap<String, String> = mutableMapOf(
		"JpAllowUpgrades" to "yes",
		"JpAllowDowngrades" to "yes",
		"JpAppVersion" to installerVersion,
		"JpConfigDir" to configDir.toString(),
	)

	/** An element that survives preprocessing, with the variables in its attributes replaced. */
	data class WixElement(val name: String, val attributes: Map<String, String>)

	/**
	 * Return [text] with each `$(var.NAME)` replaced by the value of `NAME` in [variables]. A variable the spec
	 * leaves undefined, such as the vendor's name, stays as it is written.
	 */
	fun substitute(text: String, variables: Map<String, String>): String =
		Regex("""\$\(var\.(\w+)\)""").replace(text) { match -> variables[match.groupValues[1]] ?: match.value }

	/** Return the XML document in [file], with its processing instructions kept. */
	fun parse(file: Path): Element = file.inputStream().use {
		DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(it)
	}.documentElement

	/**
	 * Walk the children of [parent] as the WiX preprocessor does: apply `define`, `undef` and `include`
	 * instructions to [variables], follow `ifdef`, `ifndef`, `else` and `endif`, and add every element that is
	 * compiled in to [kept].
	 */
	fun preprocess(parent: Node, variables: MutableMap<String, String>, kept: MutableList<WixElement>) {
		val conditions = ArrayDeque<Boolean>()
		val children = parent.childNodes
		for (index in 0 until children.length) {
			val child = children.item(index)
			val active = conditions.all { it }
			when {
				child is ProcessingInstruction -> {
					val data = child.data.trim()
					when (child.target) {
						"ifdef" -> conditions.addLast(data in variables)
						"ifndef" -> conditions.addLast(data !in variables)
						"else" -> conditions.addLast(!conditions.removeLast())
						"endif" -> conditions.removeLast()
						"define" -> if (active) {
							val (name, value) = data.split("=", limit = 2).map { it.trim() }
							variables[name] = value.removeSurrounding("\"")
						}
						"undef" -> if (active) checkNotNull(variables.remove(data)) { "$data is not defined" }
						"include" -> if (active) preprocess(parse(Path(substitute(data, variables))), variables, kept)
						else -> error("The spec does not know the instruction <?${child.target}?>")
					}
				}

				child is Element && active -> {
					val attributes = (0 until child.attributes.length).associate { attribute ->
						val node = child.attributes.item(attribute)
						node.nodeName to substitute(node.nodeValue, variables)
					}
					kept += WixElement(child.localName, attributes)
					preprocess(child, variables, kept)
				}
			}
		}
		check(conditions.isEmpty()) { "An <?ifdef?> or <?ifndef?> in ${parent.nodeName} is not closed" }
	}

	/** Return the elements of the CLI's `main.wxs` that WiX compiles in when jpackage builds the MSI. */
	fun compiledInstaller(): List<WixElement> {
		val ui = checkNotNull(System.getProperty("omnisign.test.windowsInstallerUi")) {
			"omnisign.test.windowsInstallerUi is not set; run the test through the Gradle test task"
		}
		val main = Path(ui).toAbsolutePath().resolveSibling("main.wxs")
		return mutableListOf<WixElement>().also { preprocess(parse(main), jpackageVariables(main.parent), it) }
	}

	/** Return [version]'s dotted numbers, for comparing versions as `FindRelatedProductsEx` does. */
	fun numbers(version: String): List<Int> = version.split('.').map { it.toInt() }

	/** Compare two dotted versions number by number. */
	fun compareVersions(first: String, second: String): Int =
		numbers(first).zip(numbers(second)).map { (a, b) -> a.compareTo(b) }.firstOrNull { it != 0 } ?: 0

	/** Return whether [installed] lies in the version range of the `UpgradeVersion` row [row]. */
	fun inRange(row: WixElement, installed: String): Boolean {
		val minimum = row.attributes["Minimum"]?.let { compareVersions(installed, it) }
		val maximum = row.attributes["Maximum"]?.let { compareVersions(installed, it) }
		val aboveMinimum = minimum == null || minimum > 0 || (minimum == 0 && row.attributes["IncludeMinimum"] == "yes")
		val belowMaximum = maximum == null || maximum < 0 || (maximum == 0 && row.attributes["IncludeMaximum"] == "yes")
		return aboveMinimum && belowMaximum
	}

	/**
	 * Return what running the installer does where [installed] is installed: `refused` when a custom action
	 * conditioned on a property the `Upgrade` table sets stops it, `replaced` when a row that removes products
	 * matches, and `side by side` otherwise.
	 */
	fun install(installed: String): String {
		val elements = compiledInstaller()
		val found = elements.filter { it.name == "UpgradeVersion" && inRange(it, installed) }
		val properties = found.mapNotNull { it.attributes["Property"] }
		val errors = elements.filter { it.name == "CustomAction" && it.attributes.containsKey("Error") }
			.mapNotNull { it.attributes["Id"] }
		val refused = elements.any { custom ->
			custom.name == "Custom" &&
				custom.attributes["Action"] in errors &&
				custom.attributes["Condition"] in properties
		}
		return when {
			refused -> "refused"
			found.any { it.attributes["OnlyDetect"] == "no" } -> "replaced"
			else -> "side by side"
		}
	}

	test("the installer compiles in the action that refuses a downgrade") {
		val actions = compiledInstaller().filter { it.name == "CustomAction" }.map { it.attributes["Id"] }

		actions shouldContain "JpDisallowDowngrade"
	}

	test("an older installer refuses to install over a newer CLI") {
		install("1.6.0") shouldBe "refused"
		install("2.0.0") shouldBe "refused"
	}

	test("a newer installer replaces an older CLI") {
		install("1.4.9") shouldBe "replaced"
		install("0.9.0") shouldBe "replaced"
	}

	test("the installer replaces another build of its own version") {
		install(installerVersion) shouldBe "replaced"
	}
})
