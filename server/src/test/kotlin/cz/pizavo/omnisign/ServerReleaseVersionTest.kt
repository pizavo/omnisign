package cz.pizavo.omnisign

import cz.pizavo.omnisign.config.ServerConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.io.File
import java.net.URLClassLoader

/**
 * Specs for [serverReleaseVersion]: it reads the version the build of a release writes into
 * `server-release.properties`, and knows none in any other build, whose file is empty.
 */
class ServerReleaseVersionTest : FunSpec({

	/** What a server knows as its release version when `server-release.properties` holds [contents], or is missing. */
	fun releaseVersionFrom(contents: String?): String? {
		val resources: File = tempdir()
		contents?.let { resources.resolve("server-release.properties").writeText(it) }
		return URLClassLoader(arrayOf(resources.toURI().toURL()), null).use(::serverReleaseVersion)
	}

	test("a release knows its version") {
		releaseVersionFrom("releaseVersion=2.2.0\n") shouldBe "2.2.0"
	}

	test("any other build knows none") {
		releaseVersionFrom("").shouldBeNull()
	}

	test("a server without the file knows none") {
		releaseVersionFrom(null).shouldBeNull()
	}

	test("the build puts the file on the server's classpath") {
		ServerConfig::class.java.classLoader.getResource("server-release.properties").shouldNotBeNull()
	}
})
