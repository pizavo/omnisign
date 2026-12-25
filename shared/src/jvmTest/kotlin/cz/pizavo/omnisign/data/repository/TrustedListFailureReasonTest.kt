package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.Indication
import eu.europa.esig.dss.enumerations.SubIndication
import eu.europa.esig.dss.model.job.DownloadInfoRecord
import eu.europa.esig.dss.model.job.ValidationInfoRecord
import eu.europa.esig.dss.model.tsl.LOTLInfo
import eu.europa.esig.dss.model.tsl.TLInfo
import eu.europa.esig.dss.model.tsl.TLParsingInfoRecord
import eu.europa.esig.dss.model.tsl.TLValidationJobSummary
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.validation.job.sync.SynchronizationStrategy
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk

/**
 * Verifies the reason [trustedListFailureReason] reads from the summary DSS gives after a refresh: why a list could
 * not be downloaded, why its signature did not verify or why its content could not be read, in this order, for the
 * lists the refreshed job was given and not for those a list of trusted lists points to. Also verifies that
 * [shownFailure] leaves out the credentials an address in a reason may hold.
 */
class TrustedListFailureReasonTest : FunSpec({

	val address = "https://tl.example.org/tl.xml"

	/** A download record that holds a list, or none, and whose attempt failed for [failure], if it did. */
	fun download(exists: Boolean = true, failed: Boolean = false, failure: String? = null): DownloadInfoRecord = mockk {
		every { isResultExist } returns exists
		every { isError } returns failed
		every { exceptionMessage } returns failure
	}

	/** A record of a content DSS read as a trusted list, or could not read for [failure]. */
	fun parsing(exists: Boolean = true, failure: String? = null): TLParsingInfoRecord = mockk {
		every { isResultExist } returns exists
		every { exceptionMessage } returns failure
	}

	/** A record of a signature with DSS's verdict on it, or with the [failure] that kept DSS from one. */
	fun validation(
		verdict: Indication? = null,
		because: SubIndication? = null,
		failure: String? = null,
	): ValidationInfoRecord = mockk {
		every { indication } returns verdict
		every { subIndication } returns because
		every { exceptionMessage } returns failure
	}

	/** A list at [url] with these records. */
	fun list(
		url: String = address,
		downloaded: DownloadInfoRecord = download(),
		parsed: TLParsingInfoRecord? = parsing(),
		validated: ValidationInfoRecord? = null,
	) = TLInfo(downloaded, parsed, validated, url)

	/** A list of trusted lists at [url] with these records that points to [members]. */
	fun listOfLists(url: String, downloaded: DownloadInfoRecord = download(), vararg members: TLInfo) =
		LOTLInfo(downloaded, parsing(), null, url).apply { setTlInfos(members.toList()) }

	/** A strategy that keeps out the lists at [rejected], as it keeps out one whose signature is not verified. */
	fun rejecting(vararg rejected: String) = object : SynchronizationStrategy<TLInfo, LOTLInfo> {
		override fun canBeSynchronized(document: TLInfo): Boolean = document.url !in rejected

		override fun canBeSynchronized(documentList: LOTLInfo): Boolean = documentList.url !in rejected
	}

	/** The reason of a job that was given [lists] alone and keeps out those at [rejected]. */
	fun reasonOf(vararg lists: TLInfo, rejected: Array<String> = emptyArray()): String? =
		trustedListFailureReason(TLValidationJobSummary(emptyList(), lists.toList()), rejecting(*rejected))

	test("a list that was downloaded, verified and read has no reason") {
		reasonOf(list()).shouldBeNull()
	}

	test("a list that could not be downloaded gives the reason of its loader, though an older copy is there") {
		val refused = "Unable to process GET call for url [$address]. Reason : [Not acceptable HTTP Status " +
			"(HTTP status code : 404 / reason : Not Found)]"

		reasonOf(list(downloaded = download(failed = true, failure = refused))) shouldBe refused
	}

	test("a list that was not downloaded for no known reason says only that") {
		reasonOf(list(downloaded = download(exists = false))) shouldBe "it could not be downloaded"
		reasonOf(list(downloaded = download(failed = true))) shouldBe "it could not be downloaded"
	}

	test("a list whose signature did not verify gives DSS's verdict on it") {
		val untrusted = validation(Indication.INDETERMINATE, SubIndication.NO_CERTIFICATE_CHAIN_FOUND)
		val broken = validation(Indication.TOTAL_FAILED)

		reasonOf(list(validated = untrusted), rejected = arrayOf(address)) shouldBe
			"its signature could not be verified (INDETERMINATE, NO_CERTIFICATE_CHAIN_FOUND)"
		reasonOf(list(validated = broken), rejected = arrayOf(address)) shouldBe
			"its signature could not be verified (TOTAL_FAILED)"
	}

	test("a list whose signature could not be looked at gives the reason, or says only that it did not verify") {
		val unsigned = validation(failure = "Number of signatures must be equal to 1 (currently : 0)")

		reasonOf(list(validated = unsigned), rejected = arrayOf(address)) shouldBe
			"its signature could not be verified (Number of signatures must be equal to 1 (currently : 0))"
		reasonOf(list(), rejected = arrayOf(address)) shouldBe "its signature could not be verified"
	}

	test("a list whose content could not be read as a trusted list says so, with DSS's reason if it gave one") {
		reasonOf(list(parsed = parsing(exists = false, failure = "unexpected element"))) shouldBe
			"its content could not be read as a trusted list (unexpected element)"
		reasonOf(list(parsed = parsing(exists = false))) shouldBe "its content could not be read as a trusted list"
		reasonOf(list(parsed = null)) shouldBe "its content could not be read as a trusted list"
	}

	test("the first of several lists that failed tells the reason") {
		reasonOf(
			list("https://a.example.org/tl.xml"),
			list("https://b.example.org/tl.xml", downloaded = download(failed = true, failure = "refused")),
			list("https://c.example.org/tl.xml", downloaded = download(failed = true, failure = "timed out")),
		) shouldBe "refused"
	}

	test("a list of trusted lists gives its own reason and not that of a list it points to") {
		val lotl = "https://lotl.example.org/lotl.xml"
		val member = list(downloaded = download(failed = true, failure = "member refused"))

		/** The reason of a job that was given the list of trusted lists with this [downloaded] record. */
		fun reason(downloaded: DownloadInfoRecord, vararg rejected: String) = trustedListFailureReason(
			TLValidationJobSummary(listOf(listOfLists(lotl, downloaded, member)), emptyList()),
			rejecting(*rejected),
		)

		reason(download(failed = true, failure = "LOTL refused")) shouldBe "LOTL refused"
		reason(download(), lotl) shouldBe "its signature could not be verified"
		reason(download()).shouldBeNull()
	}

	test("a reason names the list's address, in any case, and every other one without the credentials in them") {
		val url = "https://Bob:secret@tl.example.org/tl.xml?key=token"
		val elsewhere = "http://eve:hidden@192.0.2.7:8080/login?session=cookie"

		shownFailure("GET [$url] failed", url) shouldBe "GET [https://...@tl.example.org/tl.xml?...] failed"
		shownFailure("GET [${url.lowercase()}] failed", url) shouldBe
			"GET [https://...@tl.example.org/tl.xml?...] failed"
		shownFailure("sent to '$elsewhere', which failed", url) shouldBe
			"sent to 'http://...@192.0.2.7:8080/login?...', which failed"
		shownFailure("asked http://[::1]:8080/tl.xml?key=token and got 500", address) shouldBe
			"asked http://[::1]:8080/tl.xml?... and got 500"
		shownFailure("GET [$address] failed", address) shouldBe "GET [$address] failed"
	}

	test("a reason leaves out the name of the cached copy when it spells credentials, and only then") {
		val url = "https://bob:secret@tl.example.org/tl.xml"

		shownFailure("C:\\cache\\${DSSUtils.getNormalizedString(url)} (Access is denied)", url) shouldBe
			"C:\\cache\\... (Access is denied)"
		shownFailure("C:\\cache\\${DSSUtils.getNormalizedString(address)} (Access is denied)", address) shouldBe
			"C:\\cache\\https___tl_example_org_tl_xml (Access is denied)"
	}

	test("a reason stays on one line") {
		shownFailure("first\nsecond", address) shouldBe "first\\u000asecond"
	}
})
