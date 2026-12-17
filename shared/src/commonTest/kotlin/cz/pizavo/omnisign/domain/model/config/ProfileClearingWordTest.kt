package cz.pizavo.omnisign.domain.model.config

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Tests for [isProfileClearingWord], which tells the word `config profile use` reads as clearing the
 * active profile from a profile name: `none` in any case, and nothing else, not even a name that holds
 * the word or pads it with spaces.
 */
class ProfileClearingWordTest : FunSpec({

	test("takes none in any case as the word that clears the active profile") {
		listOf("none", "None", "NONE", "nOnE").forEach { isProfileClearingWord(it) shouldBe true }
	}

	test("takes a name that only holds the word, pads it or is empty as a profile name") {
		listOf("", "non", "nones", "nonesuch", " none", "none ", "no ne").forEach {
			isProfileClearingWord(it) shouldBe false
		}
	}
})
