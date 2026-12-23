package cz.pizavo.omnisign.data.util

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that [followSystemProxySettings] turns on the JDK's use of the operating system's proxy
 * settings, and keeps a value the JVM was started with.
 */
class FollowSystemProxySettingsTest : FunSpec({

	val saved = System.getProperty(USE_SYSTEM_PROXIES_PROPERTY)

	afterTest {
		if (saved == null) System.clearProperty(USE_SYSTEM_PROXIES_PROPERTY)
		else System.setProperty(USE_SYSTEM_PROXIES_PROPERTY, saved)
	}

	test("the system's proxy settings are followed when the JVM was started without a value") {
		System.clearProperty(USE_SYSTEM_PROXIES_PROPERTY)

		followSystemProxySettings()

		System.getProperty(USE_SYSTEM_PROXIES_PROPERTY) shouldBe "true"
	}

	test("a value the JVM was started with is kept") {
		System.setProperty(USE_SYSTEM_PROXIES_PROPERTY, "false")

		followSystemProxySettings()

		System.getProperty(USE_SYSTEM_PROXIES_PROPERTY) shouldBe "false"
	}
})
