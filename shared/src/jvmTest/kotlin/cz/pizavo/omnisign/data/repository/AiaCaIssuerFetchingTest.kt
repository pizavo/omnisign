package cz.pizavo.omnisign.data.repository

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.security.Security

/**
 * Verifies that [DssServiceFactory.enableAiaCaIssuerFetching] allows the JDK to download a missing
 * intermediate from DigiCert's repository alone, and leaves an allowlist the operator set intact,
 * whether as a system property or in `java.security`, where the JDK reads it as a security property.
 *
 * Both are process-global, so every test starts from the values the JVM began with, apart from the
 * ones it sets itself, and puts those values back afterwards.
 */
class AiaCaIssuerFetchingTest : FunSpec({

	val fetchingProperty = "com.sun.security.enableAIAcaIssuers"
	val allowlistProperty = "com.sun.security.allowedAIALocations"
	val digiCert = "http://cacerts.digicert.com"
	val corporatePki = "http://pki.example.com/ca/"

	val initialFetching = System.getProperty(fetchingProperty)
	val initialAllowlist = System.getProperty(allowlistProperty)
	val initialSecurityAllowlist = Security.getProperty(allowlistProperty)

	/** Set the system property [name] to [value], or clear it when [value] is `null`. */
	fun setSystemProperty(name: String, value: String?) {
		if (value == null) System.clearProperty(name) else System.setProperty(name, value)
	}

	/** Put back the values the JVM began with. */
	fun restore() {
		setSystemProperty(fetchingProperty, initialFetching)
		setSystemProperty(allowlistProperty, initialAllowlist)
		Security.setProperty(allowlistProperty, initialSecurityAllowlist ?: "")
	}

	beforeTest {
		System.clearProperty(fetchingProperty)
		System.clearProperty(allowlistProperty)
		Security.setProperty(allowlistProperty, "")
	}
	afterTest { restore() }

	test("with nothing set, fetching is turned on and allowed from DigiCert's repository alone") {
		DssServiceFactory.enableAiaCaIssuerFetching()

		System.getProperty(fetchingProperty) shouldBe "true"
		System.getProperty(allowlistProperty) shouldBe digiCert
	}

	test("an allowlist the operator set in java.security is left as the JDK reads it") {
		Security.setProperty(allowlistProperty, corporatePki)

		DssServiceFactory.enableAiaCaIssuerFetching()

		System.getProperty(allowlistProperty).shouldBeNull()
		Security.getProperty(allowlistProperty) shouldBe corporatePki
		System.getProperty(fetchingProperty) shouldBe "true"
	}

	test("the empty allowlist java.security ships with is the JDK's default, not the operator's") {
		Security.setProperty(allowlistProperty, "  ")

		DssServiceFactory.enableAiaCaIssuerFetching()

		System.getProperty(allowlistProperty) shouldBe digiCert
	}

	test("an allowlist and a fetching switch the operator set as system properties are left intact") {
		System.setProperty(allowlistProperty, corporatePki)
		System.setProperty(fetchingProperty, "false")

		DssServiceFactory.enableAiaCaIssuerFetching()

		System.getProperty(allowlistProperty) shouldBe corporatePki
		System.getProperty(fetchingProperty) shouldBe "false"
	}
})
