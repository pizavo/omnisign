package cz.pizavo.omnisign

import cz.pizavo.omnisign.config.ServerConfig
import java.util.Properties

/** The resource the Gradle task `generateReleaseProperties` writes the version of a release into. */
private const val RELEASE_PROPERTIES: String = "server-release.properties"

/**
 * The version this server was released as, or `null` when it was built without one, as for
 * development, where the version in the JAR's manifest is only a placeholder.
 *
 * @param classLoader Finds the generated `server-release.properties`.
 */
internal fun serverReleaseVersion(classLoader: ClassLoader = ServerConfig::class.java.classLoader): String? =
	classLoader.getResourceAsStream(RELEASE_PROPERTIES)
		?.use { Properties().apply { load(it) } }
		?.getProperty("releaseVersion")
