@file:OptIn(ExperimentalWasmJsInterop::class)

package cz.pizavo.omnisign.ui.platform

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsString

/**
 * The host and the port the browser's own URL parser reads in [url], as `host:port`, or an empty string when it
 * refuses [url].
 */
private fun parsedAuthority(url: String): JsString =
	js("(URL.canParse(url) ? new URL(url).hostname + ':' + new URL(url).port : '')")

/**
 * Compares [isWebUrl] with the URL parser of the browser the spec runs in, which decides whether `window.open` throws:
 * for hosts and ports of every kind, it accepts exactly those the browser reads, and reads as they are written.
 */
class WebUrlParsingTest : FunSpec({

	/** The [authorities] a link to which [isWebUrl] accepts. */
	fun accepted(authorities: List<String>) = authorities.filter { isWebUrl("https://$it/") }

	/** The [authorities] the browser reads, and reads as they are written. */
	fun readAsWritten(authorities: List<String>) = authorities.filter { authority ->
		val written = if (':' in authority) authority else "$authority:"
		parsedAuthority("https://$authority/").toString() == written
	}

	test("accepts the hosts the browser opens as they are written, and no other") {
		val hosts = listOf(
			"example.org",
			"example.org.",
			"1.example",
			"256.example",
			"0x7f.example",
			"example.0xg",
			"example.1a",
			"example.1-2",
			"0.0.0.0",
			"9.10.99.100",
			"199.200.249.250",
			"255.255.255.255",
			"256.1.1.1",
			"1.1.1.256",
			"1.1.1.300",
			"1.1.1.1000",
			"1.1.1",
			"127.1",
			"2130706433",
			"1.1.1.1.1",
			"1..1.1",
			"192.168.010.1",
			"192.168.1.08",
			"0x7f.0.0.1",
			"127.0.0.0x1",
			"127.0.0.0x",
			"192.0.2.7.",
			"example.1",
			"example.1.",
			"example.0x1f",
			"example.0X",
		)

		accepted(hosts) shouldContainExactly readAsWritten(hosts)
	}

	test("accepts the ports the browser opens, and no other") {
		val ports = listOf("0", "1", "80", "8080", "10000", "65535", "65536", "65540", "70000", "99999", "100000")
			.map { "example.org:$it" }

		accepted(ports) shouldContainExactly readAsWritten(ports)
	}
})
