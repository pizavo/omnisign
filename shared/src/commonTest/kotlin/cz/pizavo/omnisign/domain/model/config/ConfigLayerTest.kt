package cz.pizavo.omnisign.domain.model.config

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/**
 * Verifies that a frontend can read back the configuration layers from the English phrase that names them in a
 * message, and that it takes no other text for such a phrase.
 */
class ConfigLayerTest : FunSpec({

	test("the phrase of every choice of layers is read back as those layers") {
		val choices = ConfigLayer.entries.fold(listOf(emptyList<ConfigLayer>())) { made, layer ->
			made + made.map { it + layer }
		}.filter { it.isNotEmpty() }

		choices.size shouldBe 7
		choices.map { ConfigLayer.fromPhrase(ConfigLayer.phrase(it)) } shouldBe choices
	}

	test("the phrase joins the English names") {
		ConfigLayer.phrase(listOf(ConfigLayer.PROFILE)) shouldBe "profile config"
		ConfigLayer.phrase(ConfigLayer.entries) shouldBe "global config and profile config and operation overrides"
	}

	test("a text that names anything but layers is no phrase") {
		listOf("", "SHA256", "global config and", "global config and SHA256", "Global config").forEach {
			ConfigLayer.fromPhrase(it).shouldBeNull()
		}
	}
})
