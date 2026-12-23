package cz.pizavo.omnisign.data.util

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import javax.security.auth.login.AppConfigurationEntry

/**
 * Verifies that [allowSystemKerberosLogin] has the JDK's GSS-API go through the SSPI bridge on
 * Windows alone, and only where the JVM was not given [NATIVE_GSS_PROPERTY], and that the login
 * of [ticketCacheSubject] reads the ticket cache without ever asking for a password. It reads and
 * sets a map of the spec's own, never the JVM's properties, and never logs in.
 */
class SystemKerberosLoginTest : FunSpec({

	/** Run [allowSystemKerberosLogin] on [given] properties and return what it set. */
	fun setOn(isWindows: Boolean, given: Map<String, String> = emptyMap()): Map<String, String> {
		val set = mutableMapOf<String, String>()
		allowSystemKerberosLogin(isWindows, given::get) { name, value -> set[name] = value }
		return set
	}

	test("on Windows the JDK's GSS-API goes through the operating system's own") {
		setOn(isWindows = true) shouldBe mapOf(NATIVE_GSS_PROPERTY to "true")
	}

	test("on Windows a setting the JVM was given stands") {
		setOn(isWindows = true, given = mapOf(NATIVE_GSS_PROPERTY to "false")).shouldBeEmpty()
	}

	test("elsewhere the JDK keeps its own Kerberos") {
		setOn(isWindows = false).shouldBeEmpty()
	}

	test("the ticket cache is read by the JDK's Kerberos login module, which never asks for a password") {
		val entry = TICKET_CACHE_CONFIGURATION.getAppConfigurationEntry("").single()

		entry.loginModuleName shouldBe "com.sun.security.auth.module.Krb5LoginModule"
		entry.controlFlag shouldBe AppConfigurationEntry.LoginModuleControlFlag.REQUIRED
		entry.options shouldBe mapOf("useTicketCache" to "true", "doNotPrompt" to "true", "isInitiator" to "true")
	}
})
