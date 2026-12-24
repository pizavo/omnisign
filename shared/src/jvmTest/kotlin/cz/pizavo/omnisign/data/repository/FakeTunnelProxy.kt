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
 * so a request sent again needs a new connection, and over `https` a new tunnel.
 *
 * @property tunnels What each `CONNECT` in turn is answered with, the last one's answer going to those
 *   after it too: `null` opens the tunnel.
 * @property server What the server at the end of a tunnel answers.
 * @property http What it answers a request for an `http` URL.
 * @property credentials The `user:password` it asks for in `Basic` before it answers anything else, or
 *   `null` for none.
 */
class FakeTunnelProxy(
	private val tunnels: List<Answer?>,
	private val server: Answer = Answer("200 OK"),
	private val http: Answer = Answer("200 OK"),
	private val credentials: String? = null,
) : AutoCloseable {

	/** An answer: its status with the reason phrase, its headers, each a whole line, and its body. */
	class Answer(val status: String, val headers: List<String> = emptyList(), val body: ByteArray = ByteArray(0))

	/**
	 * A request it received: its request line, whether it came through a tunnel, and its `Authorization`
	 * and `Proxy-Authorization` headers.
	 */
	data class Received(
		val line: String,
		val inTunnel: Boolean,
		val authorization: String?,
		val proxyAuthorization: String?,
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
		val request = receive(connection, inTunnel = false) ?: return
		if (credentials != null && request.proxyAuthorization != FakeChallengingServer.basic(credentials)) {
			return send(connection, ASKS_FOR_LOGIN)
		}
		if (!request.line.startsWith("CONNECT ")) return send(connection, http)
		val refusal = tunnels[asked.getAndIncrement().coerceAtMost(tunnels.lastIndex)]
		if (refusal != null) return send(connection, refusal)
		connection.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".encodeToByteArray())
		val tls = certificates.computeIfAbsent(
			request.line.removePrefix("CONNECT ").substringBefore(':'),
			FakeChallengingServer::serverTls,
		)
		val tunnel = tls.socketFactory.createSocket(connection, LOOPBACK, connection.port, true) as SSLSocket
		tunnel.useClientMode = false
		tunnel.use { secure -> receive(secure, inTunnel = true)?.let { send(secure, server) } }
	}

	/** Send [answer] on [connection]. */
	private fun send(connection: Socket, answer: Answer) {
		val headers = answer.headers + "Content-Length: ${answer.body.size}" + "Connection: close"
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
		return Received(line, inTunnel, headers["authorization"], headers["proxy-authorization"])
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
		/** What it answers a request without the right login with. */
		private val ASKS_FOR_LOGIN =
			Answer("407 Proxy Authentication Required", listOf("Proxy-Authenticate: Basic realm=\"proxy\""))

		/** The address the proxy listens on. */
		private const val LOOPBACK = "127.0.0.1"

		/** How many connections may wait to be accepted. */
		private const val BACKLOG = 50
	}
}
