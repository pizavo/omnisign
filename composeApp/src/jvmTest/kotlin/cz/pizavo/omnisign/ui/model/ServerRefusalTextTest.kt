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
 * Verifies that the messages the web app shows when the server refuses a request resolve to the
 * Czech and Slovak resources, so that a web user reads why in their own language, and that each
 * English resource reads as the English template that logs and a key without a resource show. A
 * refusal of a document larger than the server accepts names that limit in each language.
 */
@OptIn(ExperimentalTestApi::class)
class ServerRefusalTextTest : FunSpec({

	val texts = listOf(
		MessageKey.SERVER_INVALID_CONFIGURATION,
		MessageKey.SERVER_TIMESTAMP_NOT_ALLOWED,
		MessageKey.SERVER_CERTIFICATE_NOT_ALLOWED,
		MessageKey.SERVER_FILE_TOO_LARGE,
		MessageKey.SERVER_OPERATION_DISABLED,
		MessageKey.SERVER_RATE_LIMIT_EXCEEDED,
		MessageKey.SERVER_TOO_MANY_DOCUMENTS,
		MessageKey.SERVER_BUSY,
		MessageKey.SERVER_UPLOAD_TOO_SLOW,
		MessageKey.SERVER_TIMESTAMP_FAILED,
		MessageKey.SERVER_ALGORITHM_EXPIRED,
		MessageKey.SERVER_KEY_EXPIRED,
		MessageKey.SERVER_CERTIFICATE_EXPIRED,
		MessageKey.SERVER_CERTIFICATE_NOT_YET_VALID,
		MessageKey.SERVER_CERTIFICATE_REVOKED,
		MessageKey.SERVER_EARLIER_CERTIFICATE_EXPIRED,
		MessageKey.ARCHIVING_SIGNATURES_BROKEN,
		MessageKey.SERVER_TOKEN_ACCESS_FAILED,
		MessageKey.SERVER_INVALID_PARAMETERS,
		MessageKey.SERVER_INVALID_POLICY,
		MessageKey.SERVER_TRUST_STORE_FAILED,
		MessageKey.VALIDATION_INVALID_DOCUMENT,
		MessageKey.DOCUMENT_UNPACKS_TOO_LARGE,
	).map { LocalizableText.of(it) } + LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE_AT_MOST, "50 MB")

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

	test("each refusal has a Czech and a Slovak message, which differ from the English and from each other") {
		val czech = resolveAll("cs")
		val slovak = resolveAll("sk")

		czech shouldHaveSize texts.size
		texts.indices.forEach { index ->
			czech[index] shouldNotBe texts[index].english()
			slovak[index] shouldNotBe texts[index].english()
			czech[index] shouldNotBe slovak[index]
		}
	}

	test("each English message reads as its English template") {
		resolveAll("en") shouldBe texts.map { it.english() }
	}

	test("a refusal of a document larger than the server accepts names that limit in every language") {
		listOf("en", "cs", "sk").forEach { tag -> resolveAll(tag).last() shouldContain "50 MB" }
	}
})
