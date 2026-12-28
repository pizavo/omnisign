package cz.pizavo.omnisign.ui.model

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import java.util.Locale

/**
 * Verifies that the messages of the timestamp, expired-algorithm and expired-key errors resolve to the Czech and
 * Slovak resources, so that the desktop and web apps show them in the user's language rather than
 * in the English the CLI and the server use, with each argument in its place.
 */
@OptIn(ExperimentalTestApi::class)
class TimestampErrorTextTest : FunSpec({

	val texts = listOf(
		LocalizableText.of(MessageKey.SIGNING_TSA_REQUIRED, "PADES_BASELINE_LT"),
		LocalizableText.of(MessageKey.SIGNING_ALGORITHM_EXPIRED, "RIPEMD160", "2014-12-31"),
		LocalizableText.of(MessageKey.TIMESTAMP_SERVER_UNREACHABLE, "http://tsa.example"),
		LocalizableText.of(MessageKey.TIMESTAMP_MALFORMED_RESPONSE, "http://tsa.example"),
		LocalizableText.of(MessageKey.TIMESTAMP_NO_TOKEN, "http://tsa.example"),
		LocalizableText.of(MessageKey.TIMESTAMP_REJECTED, "http://tsa.example", "badRequest"),
		LocalizableText.of(MessageKey.TIMESTAMP_HASH_REJECTED, "http://tsa.example", "badAlg", "SHA512"),
		LocalizableText.of(MessageKey.TIMESTAMP_SHA256_REJECTED, "http://tsa.example", "badAlg"),
		LocalizableText.of(MessageKey.TIMESTAMP_ALGORITHM_EXPIRED, "RIPEMD160", "2014-08-01"),
		LocalizableText.of(MessageKey.TIMESTAMP_PROXY_UNREACHABLE, "http://tsa.example"),
		LocalizableText.of(MessageKey.TIMESTAMP_PROXY_REFUSED, "http://tsa.example"),
		LocalizableText.of(MessageKey.TIMESTAMP_SERVER_BUSY, "http://tsa.example"),
		LocalizableText.of(MessageKey.TIMESTAMP_SERVER_BUSY_UNTIL, "http://tsa.example", "2026-03-01T12:00:00Z"),
		LocalizableText.of(MessageKey.SIGNING_KEY_EXPIRED, "RSA", "2048", "2027-01-01"),
		LocalizableText.of(MessageKey.TIMESTAMP_NOT_VERIFIED, "http://tsa.example"),
	)

	/**
	 * Resolve each of [texts] as the app does under the language [tag], and restore the JVM's default
	 * locale, which the desktop's [LocalAppLocale] sets, afterwards.
	 */
	fun resolveAll(tag: String): List<String> {
		val locale = Locale.getDefault()
		var resolved = emptyList<String>()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) {
						resolved = texts.map { it.localized() }
					}
				}
				waitUntil { resolved.isNotEmpty() }
			}
		} finally {
			Locale.setDefault(locale)
		}
		return resolved
	}

	test("each message has a Czech and a Slovak text, which differ from the English and from each other") {
		val czech = resolveAll("cs")
		val slovak = resolveAll("sk")

		czech shouldHaveSize texts.size
		texts.indices.forEach { index ->
			czech[index] shouldNotBe texts[index].english()
			slovak[index] shouldNotBe texts[index].english()
			czech[index] shouldNotBe slovak[index]
		}
	}

	test("the Czech texts put each argument in its place") {
		val czech = resolveAll("cs")

		czech[0] shouldBe
			"Pro podpis na úrovni PADES_BASELINE_LT musí být nakonfigurován server časových razítek (TSA)."
		czech[1] shouldContain "RIPEMD160"
		czech[1] shouldContain "2014-12-31"
		czech[5] shouldBe "Server časových razítek (http://tsa.example) požadavek odmítl: badRequest"
		czech[6] shouldContain "Server nepřijímá SHA512"
		czech[6] shouldContain "požadavek odmítl: badAlg."
		czech[8] shouldContain "časového razítka RIPEMD160 vypršela dne 2014-08-01"
		czech[9] shouldContain "Proxy server se nepodařilo kontaktovat"
		czech[9] shouldContain "server časových razítek (http://tsa.example)"
		czech[10] shouldContain "Proxy server nepředal požadavek serveru časových razítek (http://tsa.example)."
		czech[12] shouldContain "Server časových razítek (http://tsa.example) je právě přetížený"
		czech[12] shouldContain "nepřišel dříve než 2026-03-01T12:00:00Z."
		czech[13] shouldContain "klíče typu RSA o délce 2048 bitů vypršela dne 2027-01-01"
		czech[14] shouldContain "Server časových razítek (http://tsa.example) vrátil časové razítko, které nelze ověřit"
	}

	test("the texts about the proxy name it as the cause in each language, and the server they were for") {
		val aboutProxy = setOf(MessageKey.TIMESTAMP_PROXY_UNREACHABLE, MessageKey.TIMESTAMP_PROXY_REFUSED)
		listOf(texts.map { it.english() }, resolveAll("en"), resolveAll("cs"), resolveAll("sk")).forEach { resolved ->
			resolved.filterIndexed { index, _ -> texts[index].key in aboutProxy }.forEach { text ->
				text.lowercase().substringBefore("(http://tsa.example)") shouldContain "proxy"
				text shouldContain "(http://tsa.example)"
			}
		}
	}
})
