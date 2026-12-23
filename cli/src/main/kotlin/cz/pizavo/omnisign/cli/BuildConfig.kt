package cz.pizavo.omnisign.cli

import java.util.Properties

/**
 * Provides build-time constants injected via generated resources.
 */
object BuildConfig {
    /** What the generated `version.properties` resource holds, or nothing if it cannot be found. */
    private val properties: Properties by lazy {
        Properties().apply {
            BuildConfig::class.java.classLoader
                ?.getResourceAsStream("version.properties")
                ?.use { load(it) }
        }
    }

    /**
     * The application version read from the generated `version.properties` resource.
     * Falls back to `"unknown"` if the resource cannot be found.
     */
    val VERSION: String by lazy { properties.getProperty("version", "unknown") }

    /**
     * The version this CLI was released as, or `null` when it was built without one, as for
     * development, where [VERSION] is only a placeholder.
     */
    val RELEASE_VERSION: String? by lazy { properties.getProperty("releaseVersion") }
}
