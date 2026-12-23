package cz.pizavo.omnisign.legal

import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.core.spec.style.FunSpec
import kotlinx.serialization.json.Json
import org.jetbrains.skiko.Version

/**
 * Pins the contract between the root `:generateThirdPartyNotices` task and [ThirdPartyComponent]
 * as the desktop and web applications consume it.
 *
 * The Credits dialog reads the generated credits list at runtime from the packaged Compose
 * resource, so a change to the generator's output shape would otherwise only surface as an empty
 * dialog on a user's machine. These tests parse the very file that ships and assert the fields the
 * dialog depends on are present, including the licence attributions that the weak-copyleft
 * dependencies legally require the application to display.
 *
 * Skiko and MuPDF carry other libraries inside their binaries, so their credits name those and
 * link to the upstream list of them at the revision that ships. The tests compare each link with
 * the Skia revision Skiko reports and with the MuPDF version the build passes in as
 * `omnisign.test.mupdfVersion`, so that updating either library without its link fails here.
 *
 * The identical copy the CLI and server read from the JVM classpath is covered separately by
 * `ThirdPartyCreditsReaderTest` in `shared`.
 */
class ThirdPartyComponentTest : FunSpec({

    val resourcePath = "composeResources/omnisign.composeapp.generated.resources/files/third-party-credits.json"

    val mupdfVersionProperty = "omnisign.test.mupdfVersion"

    val json = Json { ignoreUnknownKeys = true }

    /** The components listed in the credits resource the build generates. */
    fun loadComponents(): List<ThirdPartyComponent> {
        val stream = checkNotNull(
            ThirdPartyComponentTest::class.java.classLoader.getResourceAsStream(resourcePath),
        ) { "Generated credits resource is missing: $resourcePath" }
        val text = stream.use { it.readBytes().decodeToString() }
        return json.decodeFromString(text)
    }

    test("the packaged credits resource deserializes") {
        loadComponents().size shouldBeGreaterThan 40
    }

    test("every component carries the fields the dialog renders") {
        loadComponents().forEach { component ->
            component.name.shouldNotBeBlank()
            component.licenseId.shouldNotBeBlank()
            component.licenseName.shouldNotBeBlank()
            component.licenseText.shouldNotBeBlank()
            component.artifacts shouldBeGreaterThan 0
        }
    }

    test("every component is tagged with at least one known surface") {
        val known = setOf("cli", "server", "desktop", "web")
        loadComponents().forEach { component ->
            component.surfaces.shouldNotBeEmpty()
            component.surfaces.forEach { it shouldBeIn known }
        }
    }

    test("every component counts its artifacts on each surface that contains it, and on no other") {
        loadComponents().forEach { component ->
            component.artifactsBySurface.keys shouldBe component.surfaces.toSet()
            component.artifactsBySurface.values.forEach { it shouldBeInRange 1..component.artifacts }
            component.artifacts shouldBeInRange 1..component.artifactsBySurface.values.sum()
        }
    }

    test("a component of which the desktop and web contain a part counts that part, not the total") {
        val compose = loadComponents().single { it.name == "Compose Multiplatform" }

        compose.artifactsBySurface.getValue("desktop") shouldBeLessThan compose.artifacts
        compose.artifactsBySurface.getValue("web") shouldBeLessThan compose.artifacts
    }

    test("the desktop and web surfaces select genuinely different sets") {
        val components = loadComponents()
        val desktop = components.filter { "desktop" in it.surfaces }.map { it.name }
        val web = components.filter { "web" in it.surfaces }.map { it.name }

        desktop.shouldNotBeEmpty()
        web.shouldNotBeEmpty()
        desktop shouldContain "EU DSS (Digital Signature Services)"
        web shouldNotContain "EU DSS (Digital Signature Services)"
    }

    test("the web surface credits the npm packages the browser bundle ships") {
        val web = loadComponents().filter { "web" in it.surfaces }
        val mupdf = web.singleOrNull { it.name == "MuPDF" }
        mupdf.shouldNotBeNull()
        mupdf.licenseId shouldBe "AGPL-3.0-or-later"
        mupdf.copyright.shouldNotBeNull().shouldNotBeBlank()
        mupdf.homepage.shouldNotBeNull().shouldNotBeBlank()

        loadComponents().filter { "desktop" in it.surfaces }.map { it.name } shouldNotContain "MuPDF"
    }

    test("Skiko's credit names the libraries inside it, listed at the Skia revision it is built from") {
        val skiaCommit = checkNotNull(Regex("""^m\d+-([0-9a-f]+)""").find(Version.skia)) {
            "Unexpected Skia version ${Version.skia}"
        }.groupValues[1]
        val copyright = loadComponents().single { it.name == "Skiko" }.copyright.shouldNotBeNull()

        copyright shouldContain "contain Skia and other third-party libraries"
        copyright shouldContain "at the revision Skiko ${Version.skiko} is built from: "
        copyright shouldContain "https://github.com/JetBrains/skia/blob/$skiaCommit"
        copyright shouldEndWith "/DEPS"
    }

    test("MuPDF's credit names the libraries inside it, listed at the release the web build ships") {
        val mupdfVersion = checkNotNull(System.getProperty(mupdfVersionProperty)) {
            "$mupdfVersionProperty is not set; run the spec through :composeApp:jvmTest"
        }
        val copyright = loadComponents().single { it.name == "MuPDF" }.copyright.shouldNotBeNull()

        copyright shouldContain "contains FreeType and other third-party libraries"
        copyright shouldEndWith "https://github.com/ArtifexSoftware/mupdf/tree/$mupdfVersion/thirdparty"
    }

    test("DSS is listed under the LGPL with its copyright and source location") {
        val dss = loadComponents().singleOrNull { it.name.startsWith("EU DSS") }
        dss.shouldNotBeNull()
        dss.licenseId shouldBe "LGPL-2.1-or-later"
        dss.licenseText shouldBe "LGPL-2.1.txt"
        dss.copyright.shouldNotBeNull().shouldNotBeBlank()
        dss.homepage.shouldNotBeNull().shouldNotBeBlank()
    }

    test("every weak-copyleft component states a copyright and a source location") {
        val copyleft = loadComponents().filter {
            it.licenseId.startsWith("LGPL") || it.licenseId == "MPL-2.0"
        }
        copyleft.map { it.licenseId }.distinct() shouldContain "LGPL-2.1-or-later"
        copyleft.forEach { component ->
            component.copyright.shouldNotBeNull().shouldNotBeBlank()
            component.homepage.shouldNotBeNull().shouldNotBeBlank()
        }
    }
})
