package cz.pizavo.omnisign

import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.TlsConfig
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that [unavailablePort] finds a port the server could not listen on, and names it with its address and
 * its setting, before the server changes anything a running one uses.
 *
 * Only ports of the loopback interface are opened. What a wildcard or an IPv6 host comes to is read from the
 * address handed on to a stand-in, so that nothing here can be reached from another machine.
 */
class UnavailablePortTest : FunSpec({

	timeout = 30.seconds.inWholeMilliseconds

	val loopback = InetAddress.getByName("127.0.0.1")

	/** Runs [block] with a loopback port that a socket listens on meanwhile. */
	fun <T> withTakenPort(block: (Int) -> T): T =
		ServerSocket(0, 1, loopback).use { block(it.localPort) }

	/** A loopback port that nothing listens on, which the system does not hand out again at once. */
	fun freePort(): Int = withTakenPort { it }

	/** A `tls` block that listens on [port]. */
	fun tlsOn(port: Int) = TlsConfig(keystorePath = "unused.p12", port = port)

	/** What the server, listening on loopback, says of the ports of [listen] and [tls] once it has tried them. */
	fun triedPorts(listen: ListenConfig, tls: TlsConfig? = null): String? = unavailablePort(listen, tls, ::openAndClose)

	test("ports nothing listens on are available, and stay so once they were asked for") {
		val listen = ListenConfig(port = freePort())
		val tls = tlsOn(freePort())

		repeat(2) { triedPorts(listen, tls).shouldBeNull() }
	}

	test("a taken listen.port is named with its address and its settings") {
		withTakenPort { port ->
			listOf(null, tlsOn(freePort())).forEach { tls ->
				triedPorts(ListenConfig(port = port), tls).shouldNotBeNull()
					.shouldStartWith("cannot listen on 127.0.0.1:$port (listen.host and listen.port): ")
			}
		}
	}

	test("a taken tls.port is named as such, when the server opens it") {
		withTakenPort { port ->
			val listen = ListenConfig(port = freePort())

			triedPorts(listen, tlsOn(port)).shouldNotBeNull()
				.shouldStartWith("cannot listen on 127.0.0.1:$port (listen.host and tls.port): ")
			triedPorts(listen).shouldBeNull()
		}
	}

	test("a port that only a closed connection still holds is available") {
		val port = ServerSocket(0, 1, loopback).use { server ->
			server.soTimeout = 10.seconds.inWholeMilliseconds.toInt()
			Socket(loopback, server.localPort).use { client ->
				client.soTimeout = server.soTimeout
				server.accept().close()
				client.getInputStream().read() shouldBe -1
			}
			server.localPort
		}

		triedPorts(ListenConfig(port = port)).shouldBeNull()
	}

	test("port 0 is left to the system, for both ports") {
		triedPorts(ListenConfig(port = 0), tlsOn(0)).shouldBeNull()
	}

	test("two equal ports are left to the check of the tls block, which says what to change") {
		val port = freePort()

		triedPorts(ListenConfig(port = port), tlsOn(port)).shouldBeNull()
	}

	test("both ports are opened on the host, a wildcard in any spelling included") {
		listOf("0.0.0.0", "::", "[::]", "::0").forEach { host ->
			val opened = mutableListOf<InetSocketAddress>()

			unavailablePort(ListenConfig(host, 18080), tlsOn(18443)) { opened += it }.shouldBeNull()

			withClue(host) {
				opened.map { it.address.isAnyLocalAddress to it.port } shouldContainExactly
					listOf(true to 18080, true to 18443)
			}
		}
	}

	test("an IPv6 host is written in brackets, once, and the reason the system gives follows") {
		listOf("::1", "[::1]").forEach { host ->
			val listen = ListenConfig(host, 18080)

			unavailablePort(listen, tls = null) { throw BindException("Address already in use") } shouldBe
				"cannot listen on [::1]:18080 (listen.host and listen.port): Address already in use"
		}
	}

	test("a failure without a message is named by its kind") {
		unavailablePort(ListenConfig(), tls = null) { throw IOException() } shouldBe
			"cannot listen on 127.0.0.1:18080 (listen.host and listen.port): IOException"
	}

	test("a host without an address and a port out of range are named, and neither is opened") {
		val opened = mutableListOf<InetSocketAddress>()

		unavailablePort(ListenConfig(host = "[no.such.host]"), tls = null) { opened += it } shouldBe
			"cannot listen on [no.such.host]:18080 (listen.host and listen.port): no address was found for this host"
		opened.shouldBeEmpty()

		listOf(-1, 65_536).forEach { port ->
			unavailablePort(ListenConfig(), tlsOn(port)) { opened += it } shouldBe
				"cannot listen on 127.0.0.1:$port (listen.host and tls.port): a port is a number from 0 to 65535"
		}
		opened.map { it.port }.toSet() shouldBe setOf(18080)
	}

	test("the highest port is a port") {
		unavailablePort(ListenConfig(port = 65_535), tls = null) {}.shouldBeNull()
	}

	test("the reason is one line") {
		withTakenPort { port ->
			triedPorts(ListenConfig(port = port)).shouldNotBeNull() shouldNotContain "\n"
		}
	}
})
