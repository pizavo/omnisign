package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.util.NATIVE_GSS_PROPERTY
import cz.pizavo.omnisign.data.util.ticketCacheSubject
import org.ietf.jgss.GSSManager
import javax.security.auth.Subject

/**
 * Where a proxy's `Negotiate` challenge gets its Kerberos login ([ProxySpnegoScheme]): the JDK's
 * GSS-API and the operating system's login, unless a spec gives fakes of both, as no spec may use
 * the machine's real login.
 *
 * @property gssManager Makes the GSS-API manager the token is made with.
 * @property nativeGss Whether the GSS-API is the operating system's own ([NATIVE_GSS_PROPERTY]),
 *   which finds the login itself, as the SSPI bridge does on Windows.
 * @property ticketCacheLogin Reads the ticket cache into a [Subject] for the JDK's own Kerberos, or
 *   gives `null` when there is no login.
 */
class ProxyKerberos(
	val gssManager: () -> GSSManager = GSSManager::getInstance,
	val nativeGss: Boolean = System.getProperty(NATIVE_GSS_PROPERTY) == "true",
	val ticketCacheLogin: () -> Subject? = ::ticketCacheSubject,
)
