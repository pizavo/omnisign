package cz.pizavo.omnisign.packaging

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.ProcessingInstruction
import java.net.URI
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.Path
import kotlin.io.path.inputStream
import kotlin.io.path.toPath

/**
 * Verifies what the desktop app's Windows installers do where the app is installed already: they refuse to replace a
 * newer version, and they replace an older version and another build of the same one, such as the pre-release of a
 * final version.
 *
 * jpackage builds them from its own `main.wxs`, with which an older installer replaced a newer app, and a second build
 * of the same version was refused with error 1638. `overrides.wxi` and `os-condition.wxf` in `packaging/windows` change
 * that. The spec preprocesses the `main.wxs` of the running JDK with both files as WiX does, with the variables
 * jpackage passes, and links in the fragments that something refers to. From the `Upgrade` table this yields it
 * decides what an installation does the way jpackage's `FindRelatedProductsEx` action matches installed versions
 * against its rows. Only a JDK for Windows carries `main.wxs`, so the spec runs on Windows alone. The `jvmTest` task
 * passes the folder of the two files as a system property.
 */
class WindowsInstallerDowngradeTest : FunSpec({

	/** The version the preprocessed installer carries, as jpackage passes it in `JpAppVersion`. */
	val installerVersion = "1.5.0"

	/** Return the path of [name] among jpackage's own WiX files in the running JDK, which has them on Windows only. */
	fun template(name: String): Path = URI("jrt:/jdk.jpackage/jdk/jpackage/internal/resources/$name").toPath()

	/** Whether the spec can run, which it does on every JDK for Windows that has jpackage. */
	val onWindows = System.getProperty("os.name").startsWith("Windows")

	/** An element that survives preprocessing, with the variables in its attributes and text replaced. */
	data class WixElement(
		val name: String,
		val attributes: Map<String, String>,
		val text: String,
		val children: List<WixElement>,
	) {
		/** This element and everything inside it. */
		val all: Sequence<WixElement> get() = sequenceOf(this) + children.asSequence().flatMap { it.all }
	}

	/** Return the folder with the desktop app's own WiX files. */
	fun overrides(): Path = Path(
		checkNotNull(System.getProperty("omnisign.test.windowsInstallerOverrides")) {
			"omnisign.test.windowsInstallerOverrides is not set; run the test through the Gradle jvmTest task"
		},
	)

	/**
	 * The variables jpackage defines for an application installer that matter to the upgrade logic, as
	 * `WinMsiBundler.createWixVars` in JDK 25 sets them.
	 */
	fun jpackageVariables(): MutableMap<String, String> = mutableMapOf(
		"JpAllowUpgrades" to "yes",
		"JpAllowDowngrades" to "yes",
		"JpProductCode" to "code derived from the version",
		"JpProductUpgradeCode" to "upgrade code",
		"JpAppVersion" to installerVersion,
		"JpConfigDir" to overrides().toString(),
	)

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
	 * Return the elements WiX compiles in from the children of [parent]: apply `define`, `undef` and `include`
	 * instructions to [variables] and follow `ifdef`, `ifndef`, `else` and `endif`, as its preprocessor does.
	 */
	fun preprocess(parent: Node, variables: MutableMap<String, String>): List<WixElement> {
		val conditions = ArrayDeque<Boolean>()
		val kept = mutableListOf<WixElement>()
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
						"include" -> if (active) {
							kept += preprocess(parse(Path(substitute(data, variables))), variables)
						}
						else -> error("The spec does not know the instruction <?${child.target}?>")
					}
				}

				child is Element && active -> kept += WixElement(
					name = child.localName,
					attributes = (0 until child.attributes.length).associate { attribute ->
						val node = child.attributes.item(attribute)
						node.nodeName to substitute(node.nodeValue, variables)
					},
					text = substitute(child.textContent.trim(), variables),
					children = preprocess(child, variables),
				)
			}
		}
		check(conditions.isEmpty()) { "An <?ifdef?> or <?ifndef?> in ${parent.nodeName} is not closed" }
		return kept
	}

	/** Return whether [section] defines what [reference] names, `CustomAction` for a `CustomActionRef`, say. */
	fun defines(section: WixElement, reference: WixElement): Boolean = section.all.any {
		it.name == reference.name.removeSuffix("Ref") && it.attributes["Id"] == reference.attributes["Id"]
	}

	/**
	 * Return what WiX puts into the installer: the product, and each fragment that defines something an element
	 * already in it refers to. Every other fragment is left out without a word.
	 */
	fun installer(): List<WixElement> {
		val sections = preprocess(parse(template("main.wxs")), jpackageVariables()) +
			preprocess(parse(overrides().resolve("os-condition.wxf")), mutableMapOf("JpExecutableOSVersion" to "1000"))
		val linked = sections.filter { it.name == "Product" }.toMutableList()
		do {
			val references = linked.flatMap { it.all }.filter { it.name.endsWith("Ref") }
			val added = (sections - linked.toSet()).filter { section -> references.any { defines(section, it) } }
			linked += added
		} while (added.isNotEmpty())
		return linked.flatMap { it.all }
	}

	/** Compare two dotted versions number by number, as `FindRelatedProductsEx` does. */
	fun compareVersions(first: String, second: String): Int {
		val (left, right) = listOf(first, second).map { version -> version.split('.').map(String::toInt) }
		return left.zip(right).map { (a, b) -> a.compareTo(b) }.firstOrNull { it != 0 } ?: 0
	}

	/** Return whether [installed] lies in the version range of the `UpgradeVersion` row [row]. */
	fun inRange(row: WixElement, installed: String): Boolean {
		val minimum = row.attributes["Minimum"]?.let { compareVersions(installed, it) }
		val maximum = row.attributes["Maximum"]?.let { compareVersions(installed, it) }
		val aboveMinimum = minimum == null || minimum > 0 || (minimum == 0 && row.attributes["IncludeMinimum"] == "yes")
		val belowMaximum = maximum == null || maximum < 0 || (maximum == 0 && row.attributes["IncludeMaximum"] == "yes")
		return aboveMinimum && belowMaximum
	}

	/**
	 * Return what running the installer does where [installed] is installed: `refused` when an action that ends the
	 * installation with an error runs because the versions found set the property it depends on, `replaced` when a
	 * row that removes products matches, and `side by side` otherwise. The error comes too late unless its action
	 * directly follows the one that looks for the versions, as the old version is removed further down.
	 */
	fun install(installed: String): String {
		val elements = installer()
		val upgradeCode = elements.single { it.name == "Product" }.attributes["UpgradeCode"]
		val found = elements.filter { it.name == "Upgrade" && it.attributes["Id"] == upgradeCode }
			.flatMap { it.children }
			.filter { inRange(it, installed) }
		val properties = found.map { it.attributes["Property"] }
		val errors = elements.filter { it.name == "CustomAction" && "Error" in it.attributes }
			.map { it.attributes["Id"] }
		val refused = elements.filter { it.name == "InstallExecuteSequence" }.flatMap { it.children }.any {
			it.attributes["Action"] in errors &&
				it.attributes["After"] == "JpFindRelatedProducts" &&
				it.text in properties
		}
		return when {
			refused -> "refused"
			found.any { it.attributes["OnlyDetect"] == "no" } -> "replaced"
			else -> "side by side"
		}
	}

	test("an older installer refuses to replace a newer app").config(enabled = onWindows) {
		install("1.5.1") shouldBe "refused"
		install("2.0.0") shouldBe "refused"
	}

	test("a newer installer replaces an older app").config(enabled = onWindows) {
		install("1.4.9") shouldBe "replaced"
		install("0.9.0") shouldBe "replaced"
	}

	test("the installer replaces another build of its own version").config(enabled = onWindows) {
		install(installerVersion) shouldBe "replaced"
	}

	test("every build is a product of its own to Windows Installer").config(enabled = onWindows) {
		installer().single { it.name == "Product" }.attributes["Id"] shouldBe "*"
	}

	test("os-condition.wxf differs from jpackage's only in the reference to the rules").config(enabled = onWindows) {
		val own = preprocess(parse(overrides().resolve("os-condition.wxf")), mutableMapOf()).single().children
		val jpackages = preprocess(parse(template("os-condition.wxf")), mutableMapOf()).single().children

		own.filterNot { it.name == "CustomActionRef" } shouldBe jpackages
	}
})
