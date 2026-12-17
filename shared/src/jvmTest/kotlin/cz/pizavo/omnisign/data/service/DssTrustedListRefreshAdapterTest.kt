package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.repository.TrustedListRefreshSignal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk

/**
 * Verifies that [DssTrustedListRefreshAdapter] hands its consumers the lists that the refresh signal
 * reports as not downloaded though their source refreshed, without turning them into a failure.
 */
class DssTrustedListRefreshAdapterTest : FunSpec({

	test("exposes the lists a refreshed source could not download as the signal reports them") {
		val signal = TrustedListRefreshSignal()
		val adapter = DssTrustedListRefreshAdapter(signal, mockk())

		signal.reportUndownloadedLists(listOf("eidas.gov.ie"))

		adapter.undownloadedLists.value shouldBe listOf("eidas.gov.ie")
		adapter.lastFailure.value shouldBe null
	}
})
