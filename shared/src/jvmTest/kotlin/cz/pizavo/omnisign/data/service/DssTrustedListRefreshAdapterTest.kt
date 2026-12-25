package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.repository.TrustedListRefreshSignal
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk

/**
 * Verifies that [DssTrustedListRefreshAdapter] hands its consumers the lists that the refresh signal
 * reports as not downloaded, and its warnings about those not usable, though their source refreshed,
 * without turning them into a failure.
 */
class DssTrustedListRefreshAdapterTest : FunSpec({

	test("exposes the lists a refreshed source could not download as the signal reports them") {
		val signal = TrustedListRefreshSignal()
		val adapter = DssTrustedListRefreshAdapter(signal, mockk())

		signal.reportUndownloadedLists(listOf("eidas.gov.ie"))

		adapter.undownloadedLists.value shouldBe listOf("eidas.gov.ie")
		adapter.lastFailure.value shouldBe null
	}

	test("exposes the warnings about the lists a refreshed source could not use as the signal reports them") {
		val signal = TrustedListRefreshSignal()
		val adapter = DssTrustedListRefreshAdapter(signal, mockk())
		val warning =
			LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE, "1 trusted list", "eidas.gov.ie")

		signal.reportUnusableLists(listOf(warning))

		adapter.unusableLists.value shouldBe listOf(warning)
		adapter.lastFailure.value shouldBe null
	}
})
