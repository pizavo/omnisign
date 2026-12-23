package cz.pizavo.omnisign.data.repository

import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.io.encoding.Base64

/**
 * An HTTP proxy on the loopback interface that forwards nothing: it answers every request itself
 * with [body], standing in for the proxy of a network that lets nothing out directly. A request it
 * receives names its target in absolute form, `GET http://host/path HTTP/1.1`, so [requests] tells
 * which loader reached which target through it, while the target itself is never contacted.
 *
 * With [credentials] set it asks for them, as a proxy that needs a login does: a request without the
 * matching `Proxy-Authorization` header gets `407 Proxy Authentication Required` and a `Basic`
 * challenge, and is recorded only in [refused].
 *
 * @property body What it answers each request it accepts with.
 * @property credentials The `user:password` it requires, or `null` to require none.
 * @property location Where it redirects each request it accepts to, or `null` to answer with [body].
 * @property onAccepted Called for each request it accepts, before it answers.
 */
class FakeHttpProxy(
	private val body: ByteArray = ByteArray(0),
	private val credentials: String? = null,
	private val location: String? = null,
	private val onAccepted: () -> Unit = {},
) : AutoCloseable {

	private val socket = ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK))
	private val accepted = CopyOnWriteArrayList<String>()
	private val challenged = CopyOnWriteArrayList<String>()
	private val authorizationHeaders = CopyOnWriteArrayList<String>()

	/** The host the proxy listens on. */
	val host: String = LOOPBACK

	/** The port the proxy listens on. */
	val port: Int = socket.localPort

	/** The request lines of the requests it answered with [body], in the order they came. */
	val requests: List<String>
		get() = accepted.toList()

	/** The request lines of the requests it refused for want of [credentials]. */
	val refused: List<String>
		get() = challenged.toList()

	/** The `Proxy-Authorization` headers of the requests it answered with [body]. */
	val authorizations: List<String>
		get() = authorizationHeaders.toList()

	init {
		thread(isDaemon = true, name = "fake-proxy-$port") {
			while (!socket.isClosed) {
				runCatching { socket.accept() }.onSuccess { connection ->
					thread(isDaemon = true, name = "fake-proxy-$port-exchange") { answer(connection) }
				}
			}
		}
	}

	/** Read one request from [connection], answer it and close the connection. */
	private fun answer(connection: Socket) {
		connection.use {
			val input = it.getInputStream().buffered()
			val requestLine = readLine(input) ?: return
			val headers = generateSequence { readLine(input)?.takeIf { line -> line.isNotEmpty() } }
				.map { line -> line.substringBefore(':').trim().lowercase() to line.substringAfter(':').trim() }
				.toMap()
			headers["content-length"]?.toIntOrNull()?.let { length -> input.readNBytes(length) }
			val authorization = headers["proxy-authorization"]
			val output = it.getOutputStream()
			if (credentials != null && authorization != "Basic ${Base64.encode(credentials.encodeToByteArray())}") {
				challenged += requestLine
				output.write(
					("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"proxy\"\r\n" +
						"Content-Length: 0\r\nConnection: close\r\n\r\n").encodeToByteArray()
				)
			} else {
				accepted += requestLine
				onAccepted()
				authorization?.let { header -> authorizationHeaders += header }
				val status = location?.let { target -> "302 Found\r\nLocation: $target" } ?: "200 OK"
				output.write(
					"HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".encodeToByteArray()
				)
				output.write(body)
			}
			output.flush()
		}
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
