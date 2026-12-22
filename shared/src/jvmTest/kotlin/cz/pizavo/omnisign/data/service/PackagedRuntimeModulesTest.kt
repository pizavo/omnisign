package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import java.security.Security
import java.util.ServiceLoader
import javax.accessibility.AccessibilityProvider

/**
 * Verifies that the JDK modules of the CLI and desktop packages, the only ones the specs run on, include those that are
 * loaded by name only, which the `checkRuntimeModules` task cannot find missing.
 *
 * Two hold the security providers that [DssTokenService] opens PKCS#11 tokens and the Windows certificate store with.
 * The third holds the bridge to screen readers on Windows, which AWT looks up as this spec does, and without which it
 * does not start for a user who has turned that bridge on.
 */
class PackagedRuntimeModulesTest : FunSpec({

	val windows = System.getProperty("os.name").startsWith("Windows")

	test("the security provider for PKCS#11 tokens is among them") {
		Security.getProvider("SunPKCS11").shouldNotBeNull()
	}

	test("the security provider for the Windows certificate store is among them").config(enabledIf = { windows }) {
		Security.getProvider("SunMSCAPI").shouldNotBeNull()
	}

	test("the bridge to screen readers is among them").config(enabledIf = { windows }) {
		ServiceLoader.load(AccessibilityProvider::class.java).map { it.name } shouldContain
			"com.sun.java.accessibility.AccessBridge"
	}
})
