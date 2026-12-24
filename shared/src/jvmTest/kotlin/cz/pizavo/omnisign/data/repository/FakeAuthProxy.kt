package cz.pizavo.omnisign.data.repository

import org.bouncycastle.crypto.digests.MD4Digest
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.io.encoding.Base64

/**
 * An HTTP proxy on the loopback interface that asks for a login in the schemes [offers] names, as a
 * company's proxy does, and answers each request it lets through with [body] itself, so that no
 * target is ever contacted. It keeps each connection open between requests, as `NTLM` needs.
 *
 * - `NTLM`: it answers a type 1 message with a type 2 challenge that carries a target name and
 *   target information, so the client sends an NTLMv2 response, and lets a type 3 message through
 *   only when it comes on the same connection and its response was made from [ntlmPassword], the user
 *   and the domain it names, which [ntlmLogins] records.
 * - `Negotiate`: it records the token in [negotiateTokens] and lets the request through.
 * - `Basic`: it lets the request through when the credentials decode to [basicCredentials].
 *
 * A login in `NTLM` or `Negotiate` counts for the connection it came on, whose further requests need
 * none. A login it does not accept gets a challenge for the schemes [refusalOffers] names, as from a real
 * proxy, and the connection closed. A `CONNECT` it lets through gets [body] as well, so no tunnel opens
 * unless [opensTunnels] says so. A request for a URL [redirects] names, or to [challengingHost], that it
 * lets through is answered as if that server had sent the redirect or the same challenge and the proxy
 * had passed it on.
 *
 * @property offers The schemes it names in its `Proxy-Authenticate` headers, in that order.
 * @property ntlmPassword The password an NTLM response must have been made from.
 * @property basicCredentials The `user:password` a `Basic` login must carry, or `null` to refuse every one.
 *   A spec may change it, as when an account is unlocked.
 * @property body What it answers each request it lets through with.
 * @property refusalOffers The schemes its answer to a login it does not accept names.
 * @property challengingHost The host whose server answers every request with a `407` of its own, or `null`.
 * @property closesAfterChallenge Whether it closes the connection after it has asked for a login, without
 *   saying so in the answer, as some proxies do.
 * @property redirects The URLs whose server redirects, and where to. A spec sets it later to name [port].
 * @property opensTunnels Whether a `CONNECT` it lets through opens a tunnel, which goes on under TLS with a
 *   self-signed certificate for the host it names, and at whose end the server answers with [body].
 * @property onDroppedLogin What happens when the first login comes, which it then leaves unanswered and
 *   closes the connection, or `null` to answer every login.
 * @property challengeBody The body of each `407`, such as the page a browser would show.
 * @property breaksOffLogin Whether the body of its first type 2 message breaks off, and the connection with it.
 */
class FakeAuthProxy(
	private val offers: List<String>,
	private val ntlmPassword: String = "",
	@Volatile var basicCredentials: String? = null,
	private val body: ByteArray = ByteArray(0),
	private val refusalOffers: List<String> = offers,
	private val challengingHost: String? = null,
	private val closesAfterChallenge: Boolean = false,
	@Volatile var redirects: Map<String, String> = emptyMap(),
	private val opensTunnels: Boolean = false,
	private val onDroppedLogin: (() -> Unit)? = null,
	private val challengeBody: ByteArray = ByteArray(0),
	private val breaksOffLogin: Boolean = false,
) : AutoCloseable {

	/** The user and domain a type 3 message named, and the connection it came on. */
	data class NtlmLogin(val user: String, val domain: String, val connection: Int)

	private val socket = ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK))
	private val connections = AtomicInteger()
	private val hasDroppedLogin = AtomicBoolean()
	private val hasBrokenOff = AtomicBoolean()
	private val schemes = CopyOnWriteArrayList<String>()
	private val logins = CopyOnWriteArrayList<NtlmLogin>()
	private val tokens = CopyOnWriteArrayList<ByteArray>()
	private val types = CopyOnWriteArrayList<String>()
	private val passed = CopyOnWriteArrayList<String>()
	private val serverLogins = CopyOnWriteArrayList<String>()

	/** The host the proxy listens on. */
	val host: String = LOOPBACK

	/** The port the proxy listens on. */
	val port: Int = socket.localPort

	/** How many connections it has accepted. */
	val connectionCount: Int
		get() = connections.get()

	/** The scheme of each `Proxy-Authorization` header it received, in order. */
	val schemesUsed: List<String>
		get() = schemes.toList()

	/** The `Authorization` headers it received, each meant for the server the request names. */
	val authorizations: List<String>
		get() = serverLogins.toList()

	/** The logins of the NTLM type 3 messages it accepted. */
	val ntlmLogins: List<NtlmLogin>
		get() = logins.toList()

	/** The tokens of the `Negotiate` headers it received. */
	val negotiateTokens: List<ByteArray>
		get() = tokens.toList()

	/** The request lines of the requests it let through. */
	val requests: List<String>
		get() = passed.toList()

	/** The `Content-Type` of each request it let through, empty where it had none. */
	val contentTypes: List<String>
		get() = types.toList()

	init {
		thread(isDaemon = true, name = "fake-auth-proxy-$port") {
			while (!socket.isClosed) {
				runCatching { socket.accept() }.onSuccess { connection ->
					val id = connections.incrementAndGet()
					thread(isDaemon = true, name = "fake-auth-proxy-$port-$id") { serve(connection, id) }
				}
			}
		}
	}

	/** Answer the requests that come on [connection], the [id]th, until it closes or a login fails. */
	private fun serve(connection: Socket, id: Int) {
		connection.use {
			val input = it.getInputStream().buffered()
			val output = it.getOutputStream()
			var sent: ByteArray? = null
			var isLoggedIn = false
			while (true) {
				val requestLine = readLine(input) ?: return
				val headers = generateSequence { readLine(input)?.takeIf { line -> line.isNotEmpty() } }
					.map { line -> line.substringBefore(':').trim().lowercase() to line.substringAfter(':').trim() }
					.toMap()
				headers["content-length"]?.toIntOrNull()?.let { length -> input.readNBytes(length) }
				headers["authorization"]?.let { login -> serverLogins += login }
				val authorization = headers["proxy-authorization"]
				if (authorization == null && !isLoggedIn) {
					challenge(output, offers)
					if (closesAfterChallenge) return
					continue
				}
				if (authorization != null) {
					val scheme = authorization.substringBefore(' ')
					val digest = scheme.equals("Digest", ignoreCase = true)
					val credentials = if (digest) ByteArray(0) else Base64.decode(authorization.substringAfter(' ', ""))
					schemes += scheme
					if (onDroppedLogin != null && hasDroppedLogin.compareAndSet(false, true)) return onDroppedLogin()
					val ntlm = scheme.equals("NTLM", ignoreCase = true)
					if (ntlm && messageType(credentials) == 1) {
						val nonce = ByteArray(8) { index -> (index * 31 + 7).toByte() }.also { sent = it }
						val breaksOff = breaksOffLogin && hasBrokenOff.compareAndSet(false, true)
						challenge(output, listOf("NTLM ${Base64.encode(type2(nonce))}"), if (breaksOff) 1 else 0)
						if (breaksOff) return
						continue
					}
					val negotiate = scheme.equals("Negotiate", ignoreCase = true)
					val accepted = when {
						ntlm -> sent?.let { nonce -> ntlmLogin(credentials, nonce, id) }?.also { logins += it } != null
						negotiate -> true.also { tokens += credentials }
						scheme.equals("Basic", ignoreCase = true) -> credentials.decodeToString() == basicCredentials
						else -> false
					}
					if (!accepted) return challenge(output, refusalOffers)
					isLoggedIn = ntlm || negotiate
				}
				passed += requestLine
				types += headers["content-type"].orEmpty()
				if (opensTunnels && requestLine.startsWith("CONNECT ")) return answerInTunnel(it, requestLine)
				val location = redirects[requestLine.split(' ')[1]]
				if (location != null) {
					redirect(output, location)
					continue
				}
				if (challengingHost != null && challengingHost in requestLine) {
					challenge(output, refusalOffers)
					continue
				}
				output.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n\r\n".encodeToByteArray())
				output.write(body)
				output.flush()
			}
		}
	}

	/** Open the tunnel the [connect] request line asks for on [connection], and answer the request in it. */
	private fun answerInTunnel(connection: Socket, connect: String) {
		connection.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".encodeToByteArray())
		val tls = FakeChallengingServer.serverTls(connect.removePrefix("CONNECT ").substringBefore(':'))
		val tunnel = tls.socketFactory.createSocket(connection, LOOPBACK, connection.port, true) as SSLSocket
		tunnel.useClientMode = false
		tunnel.use {
			val input = it.getInputStream().buffered()
			passed += readLine(input) ?: return
			while (readLine(input).orEmpty().isNotEmpty()) continue
			it.getOutputStream()
				.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n\r\n".encodeToByteArray() + body)
		}
	}

	/** Answer `302 Found` with a redirect to [location]. */
	private fun redirect(output: OutputStream, location: String) {
		output.write("HTTP/1.1 302 Found\r\nLocation: $location\r\nContent-Length: 0\r\n\r\n".encodeToByteArray())
		output.flush()
	}

	/**
	 * Answer `407 Proxy Authentication Required` with one `Proxy-Authenticate` header for each of [values], and with
	 * a body that lacks the last [missing] of the bytes it announces.
	 */
	private fun challenge(output: OutputStream, values: List<String>, missing: Int = 0) {
		val headers = values.joinToString("") { value -> "Proxy-Authenticate: $value\r\n" }
		val length = "Content-Length: ${challengeBody.size + missing}\r\n"
		output.write("HTTP/1.1 407 Proxy Authentication Required\r\n$headers$length\r\n".encodeToByteArray())
		output.write(challengeBody)
		output.flush()
	}

	/**
	 * The login a type 3 [message] names, when its NTLMv2 response to [challenge] was made from
	 * [ntlmPassword], the user and the domain it names, or `null` when it was not.
	 */
	private fun ntlmLogin(message: ByteArray, challenge: ByteArray, connection: Int): NtlmLogin? {
		if (messageType(message) != 3) return null
		val response = field(message, NT_RESPONSE_FIELD)
		val domain = field(message, DOMAIN_FIELD).toString(Charsets.UTF_16LE)
		val user = field(message, USER_FIELD).toString(Charsets.UTF_16LE)
		if (response.size <= NTLM_V1_RESPONSE_LENGTH) return null
		val ntHash = MD4Digest().run {
			val password = ntlmPassword.toByteArray(Charsets.UTF_16LE)
			update(password, 0, password.size)
			ByteArray(digestSize).also { doFinal(it, 0) }
		}
		val responseKey = hmacMd5(ntHash, (user.uppercase() + domain).toByteArray(Charsets.UTF_16LE))
		val blob = response.copyOfRange(PROOF_LENGTH, response.size)
		val proof = hmacMd5(responseKey, challenge + blob)
		return NtlmLogin(user, domain, connection).takeIf { proof.contentEquals(response.copyOfRange(0, PROOF_LENGTH)) }
	}

	/** A type 2 message with [challenge], the target name [TARGET] and target information naming it. */
	private fun type2(challenge: ByteArray): ByteArray {
		val target = TARGET.toByteArray(Charsets.UTF_16LE)
		val info = ByteBuffer.allocate(4 + target.size + 4).order(ByteOrder.LITTLE_ENDIAN)
			.putShort(AV_NB_DOMAIN_NAME).putShort(target.size.toShort()).put(target)
			.putShort(AV_EOL).putShort(0).array()
		return ByteBuffer.allocate(TYPE2_HEADER_LENGTH + target.size + info.size).order(ByteOrder.LITTLE_ENDIAN)
			.put(SIGNATURE).putInt(2)
			.putShort(target.size.toShort()).putShort(target.size.toShort()).putInt(TYPE2_HEADER_LENGTH)
			.putInt(TYPE2_FLAGS).put(challenge).put(ByteArray(8))
			.putShort(info.size.toShort()).putShort(info.size.toShort()).putInt(TYPE2_HEADER_LENGTH + target.size)
			.put(target).put(info).array()
	}

	/** The type of an NTLM [message], the number after its signature. */
	private fun messageType(message: ByteArray): Int =
		ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN).getInt(SIGNATURE.size)

	/** The bytes the security buffer at [offset] of [message] points to. */
	private fun field(message: ByteArray, offset: Int): ByteArray {
		val buffer = ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN)
		val length = buffer.getShort(offset).toInt() and 0xFFFF
		val start = buffer.getInt(offset + 4)
		return message.copyOfRange(start, start + length)
	}

	/** HMAC-MD5 of [data] under [key]. */
	private fun hmacMd5(key: ByteArray, data: ByteArray): ByteArray =
		Mac.getInstance("HmacMD5").run {
			init(SecretKeySpec(key, "HmacMD5"))
			doFinal(data)
		}

	/** Read a line ended by CRLF from [input], without its end, or `null` at the end of the stream. */
	private fun readLine(input: InputStream): String? {
		val line = StringBuilder()
		while (true) {
			val next = input.read()
			if (next < 0) return line.takeIf { it.isNotEmpty() }?.toString()
			if (next == '\n'.code) return line.toString().removeSuffix("\r")
			line.append(next.toChar())
		}
	}

	override fun close() {
		socket.close()
	}

	companion object {
		/** The address the proxy listens on. */
		private const val LOOPBACK = "127.0.0.1"

		/** How many connections may wait to be accepted. */
		private const val BACKLOG = 50

		/** The signature every NTLM message starts with. */
		private val SIGNATURE = "NTLMSSP\u0000".encodeToByteArray()

		/** The target name the type 2 message names. */
		private const val TARGET = "PROXYDOM"

		/** Unicode, NTLM, target requested, domain target, extended session security and target info. */
		private const val TYPE2_FLAGS = 0x00000001 or 0x00000200 or 0x00000004 or 0x00010000 or 0x00080000 or 0x00800000

		/** The length of a type 2 message before its payload. */
		private const val TYPE2_HEADER_LENGTH = 48

		/** The target information entry that names the domain. */
		private const val AV_NB_DOMAIN_NAME: Short = 2

		/** The target information entry that ends the list. */
		private const val AV_EOL: Short = 0

		/** Where a type 3 message keeps the security buffer of its NT response. */
		private const val NT_RESPONSE_FIELD = 20

		/** Where a type 3 message keeps the security buffer of its domain. */
		private const val DOMAIN_FIELD = 28

		/** Where a type 3 message keeps the security buffer of its user. */
		private const val USER_FIELD = 36

		/** The length of an NTLMv1 response; an NTLMv2 one is longer. */
		private const val NTLM_V1_RESPONSE_LENGTH = 24

		/** The length of the proof an NTLMv2 response starts with. */
		private const val PROOF_LENGTH = 16
	}
}
