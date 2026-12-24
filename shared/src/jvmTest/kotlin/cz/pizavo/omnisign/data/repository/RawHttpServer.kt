package cz.pizavo.omnisign.data.repository

import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server on the loopback interface that answers the first request on each connection with exactly the bytes
 * [answer] writes. So a spec can send what no HTTP server library would, such as a header a byte at a time ([drip])
 * or less of a body than its length says.
 *
 * It then waits for the client to close the connection, for [PATIENCE] at most, and [openConnections] tells whether
 * it has.
 */
class RawHttpServer(private val answer: OutputStream.() -> Unit) : AutoCloseable {

	private val socket = ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK))
	private val open = AtomicInteger()

	/** The server's base URL, `http://127.0.0.1:<port>`. */
	val url: String = "http://$LOOPBACK:${socket.localPort}"

	/** How many connections neither the client nor the server has closed yet. */
	val openConnections: Int
		get() = open.get()

	init {
		thread(isDaemon = true, name = "raw-http-server-${socket.localPort}") {
			while (!socket.isClosed) {
				runCatching { socket.accept() }.onSuccess { connection ->
					open.incrementAndGet()
					thread(isDaemon = true, name = "raw-http-server-${socket.localPort}-answer") {
						try {
							serve(connection)
						} catch (_: IOException) {
						} finally {
							open.decrementAndGet()
						}
					}
				}
			}
		}
	}

	/** Read the head of the request on [connection], send the answer and wait until the client has closed it. */
	private fun serve(connection: Socket) = connection.use {
		val request = it.getInputStream().bufferedReader()
		generateSequence { request.readLine() }.takeWhile { line -> line.isNotEmpty() }.count()
		it.getOutputStream().answer()
		it.soTimeout = PATIENCE.inWholeMilliseconds.toInt()
		request.read()
	}

	override fun close() = socket.close()

	companion object {
		/** The address the server listens on. */
		private const val LOOPBACK = "127.0.0.1"

		/** How many connections may wait to be accepted. */
		private const val BACKLOG = 50

		/** How long the server goes on, so that its threads end even when no client closes the connection. */
		private val PATIENCE = 15.seconds

		/** The time between two parts of an answer that is stretched. */
		private val DRIP = 50.milliseconds

		/** Send [text] as it is. */
		fun OutputStream.send(text: String) {
			write(text.encodeToByteArray())
			flush()
		}

		/** Send [part] over and over, with a short pause after each, for [PATIENCE] or until the client is gone. */
		fun OutputStream.drip(part: String = "a") = repeat((PATIENCE / DRIP).toInt()) {
			send(part)
			Thread.sleep(DRIP.inWholeMilliseconds)
		}
	}
}
