package cz.pizavo.omnisign.auth

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaInstant

/**
 * An HTTP proxy on the loopback interface that stands for the identity provider [PROVIDER] behind it too, so nothing
 * goes further. It opens a tunnel for a `CONNECT`, in which the provider answers one request under TLS, with its own
 * certificate whatever host the `CONNECT` names.
 *
 * @property credentials The `user:password` it asks for in `Basic` before it opens a tunnel, or `null` for none.
 * @property tunnels How many tunnels it opens before it refuses every other with a `403` and a page of its own.
 * @property provider What the provider answers with, in JSON, by the path of the request, or `null` for a `404`.
 */
class FakeProviderProxy(
	private val credentials: String? = null,
	private val tunnels: Int = Int.MAX_VALUE,
	private val provider: (path: String) -> String?,
) : AutoCloseable {

	private val socket = ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK))
	private val opened = AtomicInteger()
	private val inClearText = CopyOnWriteArrayList<String>()
	private val inTunnels = CopyOnWriteArrayList<String>()

	/** The host the proxy listens on. */
	val host: String = LOOPBACK

	/** The port the proxy listens on. */
	val port: Int = socket.localPort

	/** Each request it received in clear text, head and body, in the order they came. */
	val seen: List<String>
		get() = inClearText.toList()

	/** The request line of each request the provider received through a tunnel, in the order they came. */
	val requests: List<String>
		get() = inTunnels.toList()

	init {
		thread(isDaemon = true, name = "fake-provider-proxy-$port") {
			while (!socket.isClosed) {
				runCatching { socket.accept() }.onSuccess { connection ->
					thread(isDaemon = true, name = "fake-provider-proxy-$port-exchange") {
						runCatching { connection.use(::serve) }
					}
				}
			}
		}
	}

	/** Answer the request that comes on [connection], and the one that comes through the tunnel it opens. */
	private fun serve(connection: Socket) {
		val request = receive(connection) ?: return
		inClearText += request
		if (credentials != null && "Basic ${Base64.encode(credentials.encodeToByteArray())}" !in request) {
			return send(connection, "407 Login", "Proxy-Authenticate: Basic realm=\"proxy\"", REFUSAL)
		}
		if (!request.startsWith("CONNECT ") || opened.incrementAndGet() > tunnels) {
			return send(connection, "403 Forbidden", "Content-Type: text/html", REFUSAL)
		}
		connection.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".encodeToByteArray())
		val tunnel = TLS.socketFactory.createSocket(connection, LOOPBACK, connection.port, true) as SSLSocket
		tunnel.useClientMode = false
		tunnel.use { secure ->
			val line = receive(secure)?.lineSequence()?.first() ?: return
			inTunnels += line
			val answer = provider(line.split(' ')[1])
			val status = if (answer == null) "404 Not Found" else "200 OK"
			send(secure, status, "Content-Type: application/json", answer.orEmpty())
		}
	}

	/** Send an answer with this [status], [header] and [body] on [connection], and say that the connection closes. */
	private fun send(connection: Socket, status: String, header: String, body: String) {
		val content = body.encodeToByteArray()
		val head = listOf("HTTP/1.1 $status", header, "Content-Length: ${content.size}", "Connection: close", "", "")
		connection.getOutputStream().run {
			write(head.joinToString("\r\n").encodeToByteArray())
			write(content)
			flush()
		}
	}

	/** Read a request from [connection], head and body, or give `null` when none comes. */
	private fun receive(connection: Socket): String? {
		connection.soTimeout = PATIENCE_MS
		val input = connection.getInputStream()
		val head = generateSequence { readLine(input)?.takeIf { it.isNotEmpty() } }.toList()
		if (head.isEmpty()) return null
		val length = head.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
			?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
		return head.joinToString("\n", postfix = "\n\n") + input.readNBytes(length).decodeToString()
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
		/** The host of the identity provider, a name no DNS server knows. */
		const val PROVIDER = "idp.test"

		/** What stands on the page the proxy refuses a tunnel with. */
		const val REFUSAL = "This page is the proxy's own"

		/** The address the proxy listens on. */
		private const val LOOPBACK = "127.0.0.1"

		/** How many connections may wait to be accepted. */
		private const val BACKLOG = 50

		/** How long it waits for a request, in milliseconds. */
		private const val PATIENCE_MS = 20_000

		/** The password of the key stores below. */
		private const val PASSWORD = "provider"

		/** The system properties that name the JVM's trust store. */
		private val TRUST_PROPERTIES =
			listOf("javax.net.ssl.trustStore", "javax.net.ssl.trustStorePassword", "javax.net.ssl.trustStoreType")

		/** A key store with the key of [PROVIDER] and a self-signed certificate made for it. */
		private val KEY_STORE: KeyStore by lazy {
			val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
			val now = Clock.System.now()
			val name = X500Name("CN=$PROVIDER")
			val certificate = JcaX509v3CertificateBuilder(
				name,
				BigInteger.ONE,
				Date.from((now - 1.days).toJavaInstant()),
				Date.from((now + 1.days).toJavaInstant()),
				name,
				keyPair.public,
			).addExtension(
				Extension.subjectAlternativeName, false, GeneralNames(GeneralName(GeneralName.dNSName, PROVIDER)),
			).build(JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private))
			KeyStore.getInstance("PKCS12").apply {
				load(null, null)
				setKeyEntry(
					"provider",
					keyPair.private,
					PASSWORD.toCharArray(),
					arrayOf(JcaX509CertificateConverter().getCertificate(certificate)),
				)
			}
		}

		/** The TLS set-up of [PROVIDER]. */
		private val TLS: SSLContext by lazy {
			val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
				.apply { init(KEY_STORE, PASSWORD.toCharArray()) }
			SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
		}

		/** Run [block] in a JVM that trusts the certificate of [PROVIDER], and no other. */
		fun <T> trusted(block: () -> T): T {
			val file = File.createTempFile("provider-trust-", ".p12")
			val before = TRUST_PROPERTIES.associateWith(System::getProperty)
			try {
				val anchors = KeyStore.getInstance("PKCS12").apply {
					load(null, null)
					setCertificateEntry("provider", KEY_STORE.getCertificate("provider"))
				}
				file.outputStream().use { anchors.store(it, PASSWORD.toCharArray()) }
				TRUST_PROPERTIES.zip(listOf(file.absolutePath, PASSWORD, "PKCS12")).forEach { (name, value) ->
					System.setProperty(name, value)
				}
				return block()
			} finally {
				before.forEach { (name, value) ->
					if (value == null) System.clearProperty(name) else System.setProperty(name, value)
				}
				file.delete()
			}
		}
	}
}
