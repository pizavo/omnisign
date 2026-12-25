package cz.pizavo.omnisign.commands.config.tl

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustedListRefreshFailure
import cz.pizavo.omnisign.domain.model.trust.UnrefreshedTrustedList
import cz.pizavo.omnisign.domain.port.TrustedListRefreshPort
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.dsl.module
import java.io.FileNotFoundException
import kotlin.time.Clock

/**
 * Behavioral tests for `config tl refresh`.
 *
 * A script runs the refresh to keep the shared cache current, so the exit status alone must tell it
 * whether every list was refreshed: only then does the command print ✅ and exit with status 0.
 * Otherwise it names the lists that could not be refreshed, each with the reason, or says why the
 * refresh could not run, on stderr and exits with status 1. A list a refreshed list points to that
 * could not be downloaded, such as a member-state list of the EU LOTL, goes on being used from its last
 * downloaded copy, so the command names it in a warning on stderr and still exits with status 0. One that
 * was downloaded but cannot be used is named in the same way, with the reason.
 */
class TrustedListRefreshTest : FunSpec({

	val port: TrustedListRefreshPort = mockk()
	val at = Clock.System.now()
	val companyList = UnrefreshedTrustedList("Company TL", "it was refused")
	val partnerList = UnrefreshedTrustedList("Partner TL", "its signature could not be verified")

	extension(
		KoinExtension(
			module { single { port } },
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest {
		clearMocks(port)
		every { port.lastRefreshAt } returns MutableStateFlow(at)
		every { port.undownloadedLists } returns MutableStateFlow(emptyList())
		every { port.unusableLists } returns MutableStateFlow(emptyList())
	}

	/** The non-empty lines the command printed on stderr. */
	fun CliktCommandTestResult.errorLines(): List<String> = stderr.lines().filter { it.isNotEmpty() }

	/** Run `config tl refresh` and return the result. */
	fun refresh(): CliktCommandTestResult = Omnisign().test(listOf("config", "tl", "refresh"))

	test("reports a refresh of every list and exits zero") {
		coEvery { port.refreshNow() } returns null

		val result = refresh()

		result.statusCode shouldBe 0
		result.stdout shouldContain "✅ Trusted lists refreshed at "
		result.stderr shouldBe ""
	}

	test("names a custom list that could not be refreshed with the reason and exits non-zero") {
		coEvery { port.refreshNow() } returns TrustedListRefreshFailure.CustomList("Company TL", "it was refused", at)

		val result = refresh()

		result.statusCode shouldBe 1
		result.errorLines() shouldBe listOf("❌ The trusted list 'Company TL' could not be refreshed: it was refused")
		result.stdout shouldNotContain "✅"
	}

	test("names the EU LOTL when it could not be refreshed") {
		coEvery { port.refreshNow() } returns TrustedListRefreshFailure.EuLotl("it timed out", at)

		val result = refresh()

		result.statusCode shouldBe 1
		result.errorLines() shouldBe listOf(
			"❌ The EU list of trusted lists (LOTL) could not be refreshed: it timed out",
		)
	}

	test("names every custom list that could not be refreshed with its reason") {
		coEvery { port.refreshNow() } returns
			TrustedListRefreshFailure.Multiple(listOf(companyList, partnerList), at)

		val result = refresh()

		result.statusCode shouldBe 1
		result.errorLines() shouldBe listOf(
			"❌ 2 trusted lists could not be refreshed:",
			"  • Company TL: it was refused",
			"  • Partner TL: its signature could not be verified",
		)
	}

	test("names the EU LOTL first among the lists that could not be refreshed") {
		coEvery { port.refreshNow() } returns
			TrustedListRefreshFailure.EuLotlAndOthers("it timed out", listOf(companyList), at)

		val result = refresh()

		result.statusCode shouldBe 1
		result.errorLines() shouldBe listOf(
			"❌ 2 trusted lists could not be refreshed:",
			"  • EU list of trusted lists (LOTL): it timed out",
			"  • Company TL: it was refused",
		)
	}

	test("warns about a list that could not be downloaded though the list pointing to it was, and exits zero") {
		coEvery { port.refreshNow() } returns null
		every { port.undownloadedLists } returns MutableStateFlow(listOf("eidas.gov.ie"))

		val result = refresh()

		result.statusCode shouldBe 0
		result.errorLines() shouldBe listOf(
			"⚠️ The trusted list at eidas.gov.ie could not be downloaded. " +
				"Validations use its last downloaded copy, if any.",
		)
		result.stdout shouldContain "✅ Trusted lists refreshed at "
	}

	test("names each of several lists that could not be downloaded") {
		coEvery { port.refreshNow() } returns null
		every { port.undownloadedLists } returns MutableStateFlow(listOf("eidas.gov.ie", "www.gns.gov.pt"))

		val result = refresh()

		result.statusCode shouldBe 0
		result.errorLines() shouldBe listOf(
			"⚠️ 2 trusted lists could not be downloaded. " +
				"Validations use their last downloaded copies, if any:",
			"  • eidas.gov.ie",
			"  • www.gns.gov.pt",
		)
	}

	test("warns about the lists that could not be downloaded before naming those that could not be refreshed") {
		coEvery { port.refreshNow() } returns TrustedListRefreshFailure.CustomList("Company TL", "it was refused", at)
		every { port.undownloadedLists } returns MutableStateFlow(listOf("eidas.gov.ie"))

		val result = refresh()

		result.statusCode shouldBe 1
		result.errorLines() shouldBe listOf(
			"⚠️ The trusted list at eidas.gov.ie could not be downloaded. " +
				"Validations use its last downloaded copy, if any.",
			"❌ The trusted list 'Company TL' could not be refreshed: it was refused",
		)
	}

	test("warns about the lists that were downloaded but cannot be used, with the reason, and exits zero") {
		coEvery { port.refreshNow() } returns null
		every { port.undownloadedLists } returns MutableStateFlow(listOf("eidas.gov.ie"))
		every { port.unusableLists } returns MutableStateFlow(
			listOf(
				LocalizableText.of(
					MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED,
					"2 trusted lists",
					"tl.bnetza.de, www.gns.gov.pt",
				),
				LocalizableText.of(
					MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE,
					"1 trusted list",
					"sede.minetur.gob.es",
				),
			),
		)

		val result = refresh()

		result.statusCode shouldBe 0
		result.errorLines() shouldBe listOf(
			"⚠️ The trusted list at eidas.gov.ie could not be downloaded. " +
				"Validations use its last downloaded copy, if any.",
			"⚠️ Could not use 2 trusted lists (tl.bnetza.de, www.gns.gov.pt): the signature could not be " +
				"verified, so none of the certificates listed there is trusted.",
			"⚠️ Could not use 1 trusted list (sede.minetur.gob.es): the content could not be read as a " +
				"trusted list, so none of the certificates listed there is trusted.",
		)
		result.stdout shouldContain "✅ Trusted lists refreshed at "
	}

	test("says why the refresh could not run and exits non-zero") {
		val reason = "C:\\certs\\signer.cer (The system cannot find the file specified)"
		coEvery { port.refreshNow() } throws FileNotFoundException(reason)

		val result = refresh()

		result.statusCode shouldBe 1
		result.errorLines() shouldBe listOf("❌ Could not refresh the trusted lists: $reason")
		result.stdout shouldNotContain "✅"
	}
})
