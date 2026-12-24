package cz.pizavo.omnisign.data.repository

import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * An HTTP proxy on the loopback interface that answers a `CONNECT` in any way a spec chooses, and
 * stands for the servers behind it at once, so nothing goes further.
 *
 * It opens a tunnel or refuses it, as [tunnels] says. A tunnel goes on under TLS with a self-signed
 * certificate for the host the `CONNECT` names, and the server at its end answers with [server]. A
 * request in absolute form, `GET http://host/`, gets [http]. It closes each connection after its answer,
 * so a request sent again needs a new connection, and over `https` a new tunnel. Only one that
 * [renewsNonce] keeps a connection on which it has asked for a login.
 *
 * @property tunnels What each `CONNECT` in turn is answered with, the last one's answer going to those
 *   after it too: `null` opens the tunnel.
 * @property server What the server at the end of a tunnel answers.
 * @property http What it answers a request for an `http` URL.
 * @property credentials The `user:password` it asks for in `Basic` before it answers anything else, or
 *   `null` for none.
 * @property renewsNonce Whether it asks for a login in `Digest` instead, and once more, with a new nonce,
 *   on the connection the login came on, as a proxy does whose nonces run out. It checks neither login.
 * @property announcesClose Whether the answer that asks for a login says that the proxy closes the
 *   connection after it, which it does in any case.
 * @property breaksWith What it sends in the place of its answer to a `CONNECT`, byte for byte, before it
 *   closes the connection, or `null` to answer.
 * @property isSilent Whether it leaves a `CONNECT` without an answer and the connection open.
 * @property behind What it sends in clear text right behind the `200` that opens a tunnel, in one write
 *   with it.
 * @property onTunnel What it does with the connection, instead of going on under TLS, once it has sent the
 *   `200` that opens a tunnel, or `null` to go on.
 * @property late What it answers the client's part of the TLS handshake with, in clear text and in the
 *   server's place, or `null` to let the server answer.
 */
class FakeTunnelProxy(
	private val tunnels: List<Answer?>,
	private val server: Answer = Answer("200 OK"),
	private val http: Answer = Answer("200 OK"),
	private val credentials: String? = null,
	private val renewsNonce: Boolean = false,
	private val announcesClose: Boolean = true,
	private val breaksWith: ByteArray? = null,
	private val isSilent: Boolean = false,
	private val behind: ByteArray = ByteArray(0),
	private val late: ByteArray? = null,
	private val onTunnel: ((Socket) -> Unit)? = null,
) : AutoCloseable {

	/** An answer: its status with the reason phrase, its headers, each a whole line, and its body. */
	class Answer(val status: String, val headers: List<String> = emptyList(), val body: ByteArray = ByteArray(0))

	/**
	 * A request it received: its request line, whether it came through a tunnel, its `Authorization` and
	 * `Proxy-Authorization` headers, and the port of the client's end of the connection it came on.
	 */
	data class Received(
		val line: String,
		val inTunnel: Boolean,
		val authorization: String?,
		val proxyAuthorization: String?,
		val clientPort: Int,
	)

	private val socket = ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK))
	private val received = CopyOnWriteArrayList<Received>()
	private val asked = AtomicInteger()
	private val certificates = ConcurrentHashMap<String, SSLContext>()

	/** The host the proxy listens on. */
	val host: String = LOOPBACK

	/** The port the proxy listens on. */
	val port: Int = socket.localPort

	/** Every request it received, those inside a tunnel included, in the order they came. */
	val requests: List<Received>
		get() = received.toList()

	init {
		thread(isDaemon = true, name = "fake-tunnel-proxy-$port") {
			while (!socket.isClosed) {
				runCatching { socket.accept() }.onSuccess { connection ->
					thread(isDaemon = true, name = "fake-tunnel-proxy-$port-exchange") {
						runCatching { connection.use(::serve) }
					}
				}
			}
		}
	}

	/** Answer the request that comes on [connection], and the one that comes through the tunnel it opens. */
	private fun serve(connection: Socket) {
		var request = receive(connection, inTunnel = false) ?: return
		while (true) {
			val challenge = challengeTo(request.proxyAuthorization) ?: break
			val answer = Answer("407 Proxy Authentication Required", listOf("Proxy-Authenticate: $challenge"))
			send(connection, answer, keeps = renewsNonce || !announcesClose)
			if (!renewsNonce) return
			request = receive(connection, inTunnel = false) ?: return
		}
		if (!request.line.startsWith("CONNECT ")) return send(connection, http)
		if (isSilent) return awaitClose(connection)
		if (breaksWith != null) return connection.getOutputStream().write(breaksWith)
		val refusal = tunnels[asked.getAndIncrement().coerceAtMost(tunnels.lastIndex)]
		if (refusal != null) return send(connection, refusal)
		connection.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".encodeToByteArray() + behind)
		if (onTunnel != null) return onTunnel(connection)
		if (late != null) {
			connection.getInputStream().read()
			connection.getOutputStream().write(late)
			return connection.shutdownOutput()
		}
		val tls = certificates.computeIfAbsent(
			request.line.removePrefix("CONNECT ").substringBefore(':'),
			FakeChallengingServer::serverTls,
		)
		val tunnel = tls.socketFactory.createSocket(connection, LOOPBACK, connection.port, true) as SSLSocket
		tunnel.useClientMode = false
		tunnel.use { secure -> receive(secure, inTunnel = true)?.let { send(secure, server) } }
	}

	/** Wait until the client closes [connection]. */
	private fun awaitClose(connection: Socket) {
		connection.getInputStream().read()
	}

	/** The challenge that answers a request with this [login], or `null` when the proxy lets it through. */
	private fun challengeTo(login: String?): String? = when {
		renewsNonce && login == null -> "Digest realm=\"proxy\", nonce=\"first\", qop=\"auth\""
		renewsNonce && "nonce=\"first\"" in login.orEmpty() ->
			"Digest realm=\"proxy\", nonce=\"second\", qop=\"auth\", stale=true"

		credentials != null && login != FakeChallengingServer.basic(credentials) -> "Basic realm=\"proxy\""
		else -> null
	}

	/** Send [answer] on [connection], and say in it that the proxy [keeps] the connection, or that it does not. */
	private fun send(connection: Socket, answer: Answer, keeps: Boolean = false) {
		val headers = answer.headers + "Content-Length: ${answer.body.size}" +
				"Connection: ${if (keeps) "keep-alive" else "close"}"
		connection.getOutputStream().run {
			write("HTTP/1.1 ${answer.status}\r\n${headers.joinToString("\r\n")}\r\n\r\n".encodeToByteArray())
			write(answer.body)
			flush()
		}
	}

	/** Read and record a request from [connection], its body included, or give `null` when none comes. */
	private fun receive(connection: Socket, inTunnel: Boolean): Received? {
		val input = connection.getInputStream()
		val line = readLine(input) ?: return null
		val headers = generateSequence { readLine(input)?.takeIf { it.isNotEmpty() } }
			.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
		headers["content-length"]?.toIntOrNull()?.let { input.readNBytes(it) }
		return Received(line, inTunnel, headers["authorization"], headers["proxy-authorization"], connection.port)
			.also { received += it }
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
	}
}
