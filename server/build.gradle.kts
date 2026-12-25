plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktor)
    alias(libs.plugins.dokka)
    application
}

group = "cz.pizavo.omnisign"
version = project.findProperty("releaseVersion")?.toString() ?: "1.0.0"

/**
 * Compiles, tests and runs the server on a JDK 25 toolchain, whichever JDK runs Gradle itself.
 *
 * Without it the Kotlin plugin takes the bytecode target from the Gradle JVM, so a fat JAR built on
 * a newer JDK would not start in the `eclipse-temurin:25-jre-alpine` image the Dockerfile runs it in.
 */
kotlin {
    jvmToolchain(25)
}

application {
    mainClass.set("cz.pizavo.omnisign.ApplicationKt")
    
    val isDevelopment: Boolean = project.ext.has("development")
    applicationDefaultJvmArgs = listOf("-Dio.ktor.development=$isDevelopment", "--enable-native-access=ALL-UNNAMED", "--add-opens=java.smartcardio/sun.security.smartcardio=ALL-UNNAMED")
}

tasks.named<JavaExec>("run") {
    jvmArgs("--enable-native-access=ALL-UNNAMED", "--add-opens=java.smartcardio/sun.security.smartcardio=ALL-UNNAMED")
    val devServerConfig = file("src/main/resources/server.yml")
    if (devServerConfig.isFile) args("--config", devServerConfig.absolutePath)
}

dependencies {
    implementation(projects.shared)
    implementation(libs.logback)

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.cors)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.auth)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.server.auto.head.response)
    implementation(libs.ktor.server.https.redirect)
    implementation(libs.ktor.server.headers.default)
    implementation(libs.ktor.server.headers.forwarded)
    implementation(libs.ktor.server.call.id)
    implementation(libs.ktor.server.rate.limit)
    implementation(libs.ktor.serialization.json)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jackson.databind)
    implementation(libs.jackson.kotlin)
    implementation(libs.jackson.yaml)
    implementation(libs.kotlin.logging)

    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.sqlite.jdbc)

    implementation(libs.java.jwt)
    implementation(libs.jwks.rsa)

    testImplementation(libs.ktor.server.test)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.kotest.engine)
    testImplementation(libs.kotest.jvm.runner)
    testImplementation(libs.kotest.core)
    testImplementation(libs.kotest.decoroutinator)
    testImplementation(libs.mockk)
    testImplementation(libs.koin.test)
    testImplementation(libs.kotlinx.coroutines.test)

    // FakeProviderProxy makes its certificate with BouncyCastle, which DSS brings along. The server's own code
    // stays DSS-agnostic; these are test-only.
    testImplementation(project.dependencies.platform(libs.dss.bom))
    testImplementation(libs.dss.service)

    implementation(project.dependencies.platform(libs.koin.bom))
    implementation(libs.koin.ktor)

    implementation(libs.decoroutinator.jvm)
}

tasks.withType<Test> {
    useJUnitPlatform()
    jvmArgs(
        "-XX:+EnableDynamicAgentLoading",
        "-XX:+ExitOnOutOfMemoryError",
        "-Xshare:off",
        "--enable-native-access=ALL-UNNAMED",
        "--add-opens=java.smartcardio/sun.security.smartcardio=ALL-UNNAMED",
        "--add-opens=java.base/java.nio.file=ALL-UNNAMED",
        "-Domnisign.backgroundServices=off",
    )
}

/**
 * Passes the OpenAPI description of the API to the tests, so that `OpenApiSchemasTest` can compare its schemas
 * with the classes the server serializes, and runs the tests again whenever it changes.
 *
 * The path is relative to the project directory, which the tests run in, and the file is tracked by its
 * relative path, so neither puts the location of the checkout into the task's build cache key.
 */
tasks.named<Test>("test") {
    val openApiSpec = "../docs/static/openapi.yaml"
    inputs.file(openApiSpec).withPropertyName("openApiSpec").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("omnisign.test.openApiSpec", openApiSpec)
}

/**
 * Dokka configuration for the server module API documentation.
 */
dokka {
	dokkaPublications.html {
		outputDirectory.set(layout.buildDirectory.dir("dokka/html"))
	}
	pluginsConfiguration.html {
		footerMessage.set("OmniSign — server module API reference")
	}
}

/**
 * Raises the Jackson 2 that Dokka 2.3.0 brings onto its generator classpath, 2.22.2, to a
 * release without its advisories. Only documentation generation runs it.
 */
dependencies {
	constraints {
		dokkaHtmlGeneratorRuntime(libs.jackson2.bom)
	}
}

/**
 * Generates the `server-release.properties` resource, from which `serverReleaseVersion` reads the
 * version of a release, so that `GET /api/v1/credits` can link to the source under the release's tag.
 *
 * A release build sets the version with `-PreleaseVersion`. In any other build the project's version
 * is a placeholder, and the file stays empty.
 */
val generateReleaseProperties = tasks.register("generateReleaseProperties") {
    group = "build"
    description = "Generates a server-release.properties resource file containing the version of a release."
    val releaseVersionLine = project.findProperty("releaseVersion")?.toString()
        ?.takeIf { it.isNotBlank() }?.let { "releaseVersion=$it\n" }.orEmpty()
    val outputDir = layout.buildDirectory.dir("generated/release")
    inputs.property("releaseVersionLine", releaseVersionLine)
    outputs.dir(outputDir)
    doLast {
        val file = outputDir.get().asFile.resolve("server-release.properties")
        file.parentFile.mkdirs()
        file.writeText(releaseVersionLine)
    }
}

sourceSets.main {
    resources.srcDir(generateReleaseProperties)
}

/**
 * Leaves a developer's own `server.yml` and `signing.yml` out of the resources, and so out of every JAR.
 *
 * Both lie beside their examples in the resources folder, ignored by git, where the `run` task finds
 * `server.yml`. The server reads neither from the classpath, so packaging them would only hand the
 * configuration of the machine that built the JAR, with its hosts and paths, to everyone who gets it.
 */
tasks.processResources {
    exclude("server.yml", "signing.yml")
}

/**
 * Legal files bundled into the server fat JAR under `META-INF/legal/`.
 *
 * The server ships as a single merged archive inside a container image, which collapses
 * every dependency's `META-INF/LICENSE` and `META-INF/NOTICE` onto one path so that only
 * whichever jar is copied first survives. Those ambiguous paths are excluded and replaced
 * by the aggregate `:generateThirdPartyNotices` produces, so the image carries the licence
 * of every library it runs — EU DSS included, whose own artifacts ship none.
 */
val bundledLegalFiles: List<File> = listOf(
    rootProject.file("LICENSE.md"),
    rootProject.file("NOTICE.md"),
    rootProject.file("THIRD-PARTY.md"),
)

/**
 * Writes the server's version into the manifest of its JAR, which the fat JAR's manifest inherits,
 * so that `GET /api/v1/health` reports the release that runs; a release build sets the version with
 * `-PreleaseVersion`. Nothing else stamps it: neither Ktor's plugin nor Shadow adds one.
 */
tasks.jar {
    manifest {
        attributes(
            "Implementation-Title" to "OmniSign Server",
            "Implementation-Version" to project.version.toString(),
        )
    }
}

/**
 * Builds the fat JAR that is published on its own and copied into the container image.
 *
 * The manifest carries the two JVM options `java -jar` cannot be given any other way, so running the
 * JAR directly behaves like the start scripts and the `run` task, which pass the same options:
 * `Enable-Native-Access` for the native libraries, and `Add-Opens` for the JDK-internal
 * `sun.security.smartcardio` package that PC/SC stale-context recovery reflects into. The CLI's fat
 * JAR carries the same two.
 */
tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
    manifest {
        attributes["Enable-Native-Access"] = "ALL-UNNAMED"
        attributes["Add-Opens"] = "java.smartcardio/sun.security.smartcardio"
    }
    exclude(
        "META-INF/LICENSE",
        "META-INF/LICENSE.txt",
        "META-INF/LICENSE.md",
        "META-INF/NOTICE",
        "META-INF/NOTICE.txt",
        "META-INF/NOTICE.md",
        "META-INF/DEPENDENCIES",
        "META-INF/LGPL2.1",
        "META-INF/AL2.0",
    )
    filesMatching("META-INF/*.kotlin_module") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }

    from(bundledLegalFiles) { into("META-INF/legal") }
    from(rootProject.file("licenses")) { into("META-INF/legal/licenses") }
}

/**
 * Adds the `pitest` task, which mutation-tests the classes a change touches; see `gradle/pitest.gradle.kts`.
 */
apply(from = rootDir.resolve("gradle/pitest.gradle.kts"))
