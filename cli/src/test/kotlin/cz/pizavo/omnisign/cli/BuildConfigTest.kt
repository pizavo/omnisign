package cz.pizavo.omnisign.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.util.Properties

/**
 * Specs for [BuildConfig] against the `version.properties` the build of these specs generated: it knows the version,
 * and a release version only when the build was given one, which then is the version too.
 */
class BuildConfigTest : FunSpec({

	val generated = Properties().apply {
		BuildConfig::class.java.classLoader.getResourceAsStream("version.properties").shouldNotBeNull().use { load(it) }
	}

	test("the version is the one the build wrote down") {
		BuildConfig.VERSION shouldBe generated.getProperty("version").shouldNotBeNull()
	}

	test("the release version is the version in a release build, and missing in any other") {
		val released = generated.containsKey("releaseVersion")

		BuildConfig.RELEASE_VERSION shouldBe if (released) BuildConfig.VERSION else null
	}
})
