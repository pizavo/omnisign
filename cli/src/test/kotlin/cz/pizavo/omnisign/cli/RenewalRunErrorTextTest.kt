package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.domain.model.result.RenewalRunError
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies how `schedule status` words an error of the last renewal run: the job is named for an error of
 * its configuration as for one of a file, and an error an earlier version recorded, which names no job,
 * leaves no gap in its place.
 */
class RenewalRunErrorTextTest : FunSpec({

	test("an error of a file names the job, the file and the reason") {
		RenewalRunError(path = "/archive/contract.pdf", message = "tsa down", job = "nightly").statusText() shouldBe
				"job 'nightly': /archive/contract.pdf: tsa down"
	}

	test("a configuration error, which is about no file, names the job and the reason") {
		RenewalRunError(path = "", message = "Profile 'archive' does not exist", job = "nightly").statusText() shouldBe
				"job 'nightly': Profile 'archive' does not exist"
	}

	test("an error an earlier version recorded names what it has") {
		RenewalRunError(path = "/archive/contract.pdf", message = "tsa down").statusText() shouldBe
				"/archive/contract.pdf: tsa down"
		RenewalRunError(path = "", message = "Profile 'archive' does not exist").statusText() shouldBe
				"Profile 'archive' does not exist"
	}
})
