package cz.pizavo.omnisign.data.util

import io.github.oshai.kotlinlogging.KotlinLogging
import javax.security.auth.Subject
import javax.security.auth.login.AppConfigurationEntry
import javax.security.auth.login.Configuration
import javax.security.auth.login.LoginContext
import javax.security.auth.login.LoginException

private val logger = KotlinLogging.logger {}

/**
 * The JVM property that, set to `true`, has the JDK's GSS-API use the operating system's own: on
 * Windows the SSPI bridge the JDK ships, which takes the Kerberos login of the user signed in.
 */
const val NATIVE_GSS_PROPERTY = "sun.security.jgss.native"

/** The JAAS login module that reads a Kerberos ticket cache. */
private const val KERBEROS_LOGIN_MODULE = "com.sun.security.auth.module.Krb5LoginModule"

/**
 * The JAAS configuration of [ticketCacheSubject]: the ticket cache alone, never a prompt for a
 * password, and only for the client side of a login. `internal` so that a spec can check it
 * without a login.
 */
internal val TICKET_CACHE_CONFIGURATION: Configuration = object : Configuration() {
	override fun getAppConfigurationEntry(name: String?): Array<AppConfigurationEntry> = arrayOf(
		AppConfigurationEntry(
			KERBEROS_LOGIN_MODULE,
			AppConfigurationEntry.LoginModuleControlFlag.REQUIRED,
			mapOf("useTicketCache" to "true", "doNotPrompt" to "true", "isInitiator" to "true"),
		),
	)
}

/**
 * Let a proxy's `Negotiate` challenge be answered on Windows with the domain login of the user
 * signed in: it sets [NATIVE_GSS_PROPERTY] to `true`, so that the JDK's GSS-API goes through the
 * SSPI bridge the JDK ships, unless the JVM was given the property. Elsewhere the JDK's own Kerberos
 * reads the ticket cache `kinit` fills ([ticketCacheSubject]). Each entry point calls it first, as
 * the JDK reads [NATIVE_GSS_PROPERTY] once.
 *
 * @param isWindows Whether the operating system is Windows.
 * @param property Reads a JVM property, the JVM's own unless a spec fakes it.
 * @param setProperty Sets a JVM property, the JVM's own unless a spec fakes it.
 */
fun allowSystemKerberosLogin(
	isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows"),
	property: (String) -> String? = System::getProperty,
	setProperty: (String, String) -> Unit = { name, value -> System.setProperty(name, value) },
) {
	if (isWindows && property(NATIVE_GSS_PROPERTY) == null) setProperty(NATIVE_GSS_PROPERTY, "true")
}

/**
 * The Kerberos login the operating system's ticket cache holds, read into a [Subject] by the JDK's
 * own Kerberos, or `null` when there is none. It never asks for a password: the JDK's default login
 * would ask for one on the console. The JDK reads a ticket cache kept in a file, the one
 * `KRB5CCNAME` names or the default one of the platform, and not one kept by a service.
 */
fun ticketCacheSubject(): Subject? =
	try {
		LoginContext("", Subject(), null, TICKET_CACHE_CONFIGURATION).apply { login() }.subject
	} catch (e: LoginException) {
		logger.debug { "No Kerberos ticket cache to answer a proxy with: ${e.message}" }
		null
	}
