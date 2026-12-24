package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.auth.AuthenticatedPrincipal
import cz.pizavo.omnisign.config.parseIpLiteral
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.*
import java.net.Inet6Address
import java.net.InetAddress

/**
 * The client the server counts a request against. Two requests with equal keys come from one client.
 *
 * The rate limits count by [addressKey], because they apply before the server knows who has signed in, and the turns
 * for documents by [clientKey].
 */
sealed interface ClientKey {

	/**
	 * A signed-in user, from whatever address.
	 *
	 * @property providerName The identity provider the user signed in through.
	 * @property userId The user's ID there, which only that provider keeps unique.
	 */
	data class User(val providerName: String, val userId: String) : ClientKey

	/**
	 * Whoever sends requests from [network].
	 *
	 * @property network An IPv4 address as it is, or the first address of an IPv6 address's /64 network.
	 */
	data class Address(val network: InetAddress) : ClientKey

	/**
	 * Every request whose sender's address the server cannot tell. They all count as one client, since a key for
	 * each text found in place of an address would give a client a new quota with every new text.
	 */
	data object UnknownAddress : ClientKey
}

/** The client this call counts against: the user who is signed in, or else whoever [addressKey] names. */
fun ApplicationCall.clientKey(): ClientKey =
	principal<AuthenticatedPrincipal>()?.let { ClientKey.User(it.providerName, it.userId) } ?: addressKey()

/**
 * The client this call counts against by its address: the TCP peer's, or the one a trusted proxy forwarded (see
 * [configureForwardedHeaders][cz.pizavo.omnisign.plugins.configureForwardedHeaders]).
 */
fun ApplicationCall.addressKey(): ClientKey = addressKeyOf(request.origin.remoteAddress)

/**
 * The client that sends from [remoteAddress].
 *
 * An IPv6 address counts by its /64 network. That is the smallest network a site is normally given, and a device in
 * it may take any of its addresses and change them at will, so a key for each address would let one user pass for as
 * many clients as they like. Whoever holds a larger network, such as a /56, still counts once for each /64 in it.
 *
 * Every spelling of an address gives the same key. An IPv4 address written as IPv6 counts as the IPv4 address, both
 * as Java's sockets write one (`::ffff:192.0.2.1`) and as a translator does in front of a server that has only IPv6
 * (`64:ff9b::192.0.2.1`, RFC 6052), where every IPv4 client would share one network otherwise. A zone
 * (`fe80::1%eth0`), which names an interface of the server's rather than a part of the address, is left out. A text
 * that is no address gives [ClientKey.UnknownAddress]: Ktor's Netty engine reports `unknown` when it has no address,
 * and the peer's host name in place of its address once anything has asked for that connection's `remoteHost`, which
 * looks the name up.
 *
 * @param remoteAddress The address as the call's origin gives it.
 * @return The key of the client.
 */
internal fun addressKeyOf(remoteAddress: String): ClientKey {
	val address = parseIpLiteral(remoteAddress.removeSurrounding("[", "]").substringBefore('%'))
		?: return ClientKey.UnknownAddress
	if (address !is Inet6Address) return ClientKey.Address(address)
	val bytes = address.address
	val client = if (bytes.copyOf(TRANSLATED_IPV4_PREFIX.size).contentEquals(TRANSLATED_IPV4_PREFIX)) {
		bytes.copyOfRange(TRANSLATED_IPV4_PREFIX.size, IPV6_ADDRESS_BYTES)
	} else {
		bytes.copyOf(IPV6_NETWORK_BYTES).copyOf(IPV6_ADDRESS_BYTES)
	}
	return ClientKey.Address(InetAddress.getByAddress(client))
}

/** The 96 bits a translator writes in front of an IPv4 address to make it IPv6, `64:ff9b::/96` (RFC 6052). */
private val TRANSLATED_IPV4_PREFIX: ByteArray = InetAddress.ofLiteral("64:ff9b::").address.copyOf(12)

/** How many bytes of an IPv6 address name its /64 network. */
private const val IPV6_NETWORK_BYTES = 8

/** How many bytes an IPv6 address has. */
private const val IPV6_ADDRESS_BYTES = 16
