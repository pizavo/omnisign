package cz.pizavo.omnisign.data.repository

import org.ietf.jgss.GSSContext
import org.ietf.jgss.GSSCredential
import org.ietf.jgss.GSSException
import org.ietf.jgss.GSSManager
import org.ietf.jgss.GSSName
import org.ietf.jgss.Oid
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.security.Provider
import java.util.concurrent.CopyOnWriteArrayList
import javax.security.auth.Subject

/**
 * A GSS-API that stands in for the operating system's Kerberos login in specs: each security
 * context it makes answers with [token], or throws [failure] when given. It records the service
 * each name was made for in [names] and the subject each token was made under in [subjects], and
 * refuses everything a `Negotiate` scheme does not need.
 *
 * Its names and contexts are the JDK's own dynamic proxies, as `java.security.jgss` does not open
 * its package to the subclasses a mocking library makes.
 *
 * @property token The token every context answers with.
 * @property failure What every context throws in place of a token, or `null` to answer.
 */
class FakeGssManager(
	private val token: ByteArray,
	private val failure: GSSException? = null,
) : GSSManager() {

	/** The service each name was made for, as `service@host`. */
	val names: MutableList<String> = CopyOnWriteArrayList()

	/** The subject each token was made under, `null` where there was none. */
	val subjects: MutableList<Subject?> = CopyOnWriteArrayList()

	private val name: GSSName = fake(GSSName::class.java) { proxy, method, _ ->
		if (method.name == "canonicalize") proxy else unsupported(method)
	}

	private val context: GSSContext = fake(GSSContext::class.java) { _, method, _ ->
		when {
			method.name == "initSecContext" && method.returnType == ByteArray::class.java -> {
				subjects += Subject.current()
				failure?.let { throw it }
				token
			}
			method.returnType == Void.TYPE -> null
			else -> unsupported(method)
		}
	}

	override fun createName(nameStr: String, nameType: Oid?): GSSName = name.also { names += nameStr }

	override fun createContext(peer: GSSName?, mech: Oid?, myCred: GSSCredential?, lifetime: Int): GSSContext =
		context

	override fun getMechs(): Array<Oid> = throw UnsupportedOperationException()

	override fun getNamesForMech(mech: Oid?): Array<Oid> = throw UnsupportedOperationException()

	override fun getMechsForName(nameType: Oid?): Array<Oid> = throw UnsupportedOperationException()

	override fun createName(name: ByteArray?, nameType: Oid?): GSSName = throw UnsupportedOperationException()

	override fun createName(nameStr: String?, nameType: Oid?, mech: Oid?): GSSName =
		throw UnsupportedOperationException()

	override fun createName(name: ByteArray?, nameType: Oid?, mech: Oid?): GSSName =
		throw UnsupportedOperationException()

	override fun createCredential(usage: Int): GSSCredential = throw UnsupportedOperationException()

	override fun createCredential(name: GSSName?, lifetime: Int, mech: Oid?, usage: Int): GSSCredential =
		throw UnsupportedOperationException()

	override fun createCredential(name: GSSName?, lifetime: Int, mechs: Array<out Oid>?, usage: Int): GSSCredential =
		throw UnsupportedOperationException()

	override fun createContext(myCred: GSSCredential?): GSSContext = throw UnsupportedOperationException()

	override fun createContext(interProcessToken: ByteArray?): GSSContext = throw UnsupportedOperationException()

	override fun addProviderAtFront(p: Provider?, mech: Oid?): Unit = throw UnsupportedOperationException()

	override fun addProviderAtEnd(p: Provider?, mech: Oid?): Unit = throw UnsupportedOperationException()

	companion object {
		/**
		 * A dynamic proxy of [type] that answers the methods of [Any] itself and hands every other to
		 * [answer], given the proxy, the method and its arguments.
		 */
		private fun <T> fake(type: Class<T>, answer: (Any, Method, Array<out Any?>?) -> Any?): T =
			type.cast(
				Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, arguments ->
					when (method.name) {
						"equals" -> proxy === arguments?.firstOrNull()
						"hashCode" -> System.identityHashCode(proxy)
						"toString" -> "fake ${type.simpleName}"
						else -> answer(proxy, method, arguments)
					}
				},
			)

		/** Refuse [method], which a `Negotiate` scheme does not call. */
		private fun unsupported(method: Method): Nothing = throw UnsupportedOperationException(method.name)
	}
}
