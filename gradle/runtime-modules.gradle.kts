import java.io.DataInputStream
import java.lang.module.Configuration
import java.lang.module.ModuleFinder
import java.util.zip.ZipFile
import org.gradle.internal.os.OperatingSystem

/**
 * The JDK modules of the Java runtime that the CLI and desktop packages carry, for the system the build runs on, the
 * only one it can package for. Both build scripts read them from `extra["packagedRuntimeModules"]`.
 *
 * They have to be named, because the apps run from the classpath, which does not tell the packaging tools what it
 * needs. Without a list, jpackage leaves out the security providers for PKCS#11 tokens and the Windows certificate
 * store, and Compose all but four modules. Every module of the JDK would do as well, but would add about 30 MB to a
 * CLI download and 170 MB to a desktop one, since the JetBrains Runtime includes a Chromium browser.
 *
 * Every module that a class on their runtime classpaths refers to is here, even one the app may never need: those
 * add about 2 MB to a runtime of more than 80 MB, while one that is missing breaks the installed app and nothing
 * before it. `checkRuntimeModules` finds a missing one. `jdk.net` opens every connection of `httpclient5`, and
 * `java.security.jgss` holds the GSS-API with which a proxy's Kerberos (`Negotiate`) challenge is answered, with the
 * bridge to the Windows login. `jdk.security.auth` has two uses. It lets dbus-java log in to the session bus on Linux,
 * without which no Secret Service keyring is reachable, and it holds `Krb5LoginModule`, which reads the Kerberos ticket
 * cache on Linux and macOS for that challenge.
 *
 * The check cannot find three of them missing, because they are loaded by name only: `jdk.crypto.cryptoki`, the
 * security provider for PKCS#11 tokens, and on Windows `jdk.crypto.mscapi`, the one for the Windows certificate store,
 * and `jdk.accessibility`, the bridge to screen readers, without which AWT does not start for a user who has turned
 * that bridge on. JAAS loads `Krb5LoginModule` by name as well, so the check asks for `jdk.security.auth` only as long
 * as dbus-java is on the classpath; without the module, the Kerberos login would fail without a word, as it does where
 * there is no ticket. `PackagedRuntimeModulesTest` in `shared` finds all four.
 */
val packagedRuntimeModules: List<String> = listOf(
	"java.compiler",
	"java.desktop",
	"java.instrument",
	"java.logging",
	"java.management",
	"java.naming",
	"java.security.jgss",
	"java.smartcardio",
	"java.sql",
	"java.xml.crypto",
	"jdk.crypto.cryptoki",
	"jdk.net",
	"jdk.security.auth",
	"jdk.unsupported",
) + if (OperatingSystem.current().isWindows) listOf("jdk.accessibility", "jdk.crypto.mscapi") else emptyList()

extra["packagedRuntimeModules"] = packagedRuntimeModules

/**
 * Runs the JVM specs on the packaged modules alone, so that they fail where the installed app would, also for a class
 * that is loaded by name. The specs need three modules more: MockK attaches its agent through `jdk.attach`, their HTTP
 * servers come from `jdk.httpserver`, and `FileReplacementTest` gets POSIX permissions on Windows from a ZIP file
 * system, which is in `jdk.zipfs`.
 *
 * The option comes from an argument provider rather than `jvmArgs`, because the `pitest` task hands `jvmArgs` to PIT as
 * one list separated by commas, which would cut the module names apart.
 */
tasks.withType<Test>().configureEach {
	val modules = (packagedRuntimeModules + listOf("jdk.attach", "jdk.httpserver", "jdk.zipfs")).joinToString(",")
	jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("--limit-modules", modules) })
}

/**
 * Fails when a class of the module, or of anything on its runtime classpath, refers to a JDK module that the packaged
 * Java runtime lacks, and names the classes that do.
 *
 * It covers the code that no spec runs. A library upgrade can start to use another module without a word: `httpclient5`
 * 5.6 began to use `jdk.net`, and every HTTP request of desktop 1.16.0 and CLI 1.22.0 failed with a
 * `NoClassDefFoundError`, though every test had passed on a full JDK.
 *
 * It reads the class references of every class file in every JAR, those for newer Java versions in a multi-release JAR
 * included, and looks each up among the modules of the JDK that runs Gradle.
 */
val checkRuntimeModules = tasks.register("checkRuntimeModules") {
	group = "verification"
	description = "Checks that the packaged Java runtime has every JDK module the runtime classpath refers to."

	val multiplatform = plugins.hasPlugin("org.jetbrains.kotlin.multiplatform")
	val jars = files(
		configurations.named(if (multiplatform) "jvmRuntimeClasspath" else "runtimeClasspath"),
		tasks.named(if (multiplatform) "jvmJar" else "jar"),
	)
	val modules = packagedRuntimeModules
	val report = layout.buildDirectory.file("reports/runtime-modules/missing.txt")

	inputs.files(jars).withPropertyName("runtimeClasspath").withNormalizer(ClasspathNormalizer::class.java)
	inputs.property("modules", modules)
	outputs.file(report)

	doLast {
		val system = ModuleFinder.ofSystem()
		val packaged = Configuration.empty().resolve(system, ModuleFinder.of(), modules)
			.modules().map { it.name() }.toSet()
		val moduleOfClass = buildMap {
			system.findAll().filter { it.descriptor().name() !in packaged }.forEach { module ->
				module.open().use { reader ->
					reader.list().filter { it.endsWith(".class") && it != "module-info.class" }
						.forEach { put(it.removeSuffix(".class"), module.descriptor().name()) }
				}
			}
		}
		val classReferences = { input: DataInputStream ->
			input.skipNBytes(8)
			val size = input.readUnsignedShort()
			val texts = arrayOfNulls<String>(size)
			val classes = mutableListOf<Int>()
			var index = 1
			while (index < size) {
				when (val tag = input.readUnsignedByte()) {
					1 -> texts[index] = input.readUTF()
					7 -> classes += input.readUnsignedShort()
					8, 16, 19, 20 -> input.skipNBytes(2)
					15 -> input.skipNBytes(3)
					3, 4, 9, 10, 11, 12, 17, 18 -> input.skipNBytes(4)
					5, 6 -> {
						input.skipNBytes(8)
						index++
					}
					else -> throw GradleException("unknown constant pool tag $tag")
				}
				index++
			}
			classes.mapNotNull { texts[it] }
		}

		val missing = sortedMapOf<String, MutableSet<String>>()
		jars.files.filter { it.isFile && it.extension == "jar" }.forEach { jar ->
			ZipFile(jar).use { zip ->
				zip.entries().asSequence()
					.filter { it.name.endsWith(".class") && !it.name.endsWith("module-info.class") }
					.forEach { entry ->
						DataInputStream(zip.getInputStream(entry).buffered()).use(classReferences).forEach { name ->
							moduleOfClass[name]?.let { module ->
								missing.getOrPut(module) { sortedSetOf() } += "${jar.name}: ${entry.name} uses $name"
							}
						}
					}
			}
		}

		val problems = missing.map { (module, users) ->
			"The packaged runtime lacks $module:\n" + users.joinToString("\n") { "  $it" }
		}.joinToString("\n")
		report.get().asFile.writeText(problems)
		if (missing.isNotEmpty()) {
			throw GradleException("$problems\nAdd the module to packagedRuntimeModules in gradle/runtime-modules.gradle.kts.")
		}
	}
}

tasks.named("check") { dependsOn(checkRuntimeModules) }
