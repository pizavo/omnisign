package cz.pizavo.omnisign.commands.algorithms

import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Behavioral tests for `algorithms encryption list`, which lists the encryption (signing key)
 * algorithms as text, or with `--json` as a JSON object and nothing else on stdout.
 */
class AlgorithmsEncryptionListTest : FunSpec({

	test("lists every algorithm as text with the hash algorithms it signs with") {
		val result = Omnisign().test(listOf("algorithms", "encryption", "list"))

		result.statusCode shouldBe 0
		val lines = result.stdout.lines()
		lines shouldContain "  SUPPORTED ENCRYPTION ALGORITHMS (${EncryptionAlgorithm.entries.size})"
		lines shouldContain "  DSA"
		lines shouldContain "    ${EncryptionAlgorithm.DSA.description}"
		lines shouldContain "    ⚠️  ${EncryptionAlgorithm.DSA.notes}"
		lines shouldContain "    Compatible hash algorithms: SHA256, SHA384, SHA512, SHA3_256, SHA3_384, SHA3_512"
		lines shouldContain "  Use --encryption-algorithm <NAME> to select an algorithm."
	}

	test("writes the listing as JSON with --json, an algorithm that fixes its hash with an empty list") {
		val result = Omnisign().test(listOf("--json", "algorithms", "encryption", "list"))

		result.statusCode shouldBe 0
		val json = Json.parseToJsonElement(result.stdout).jsonObject
		json.keys shouldBe setOf("success", "algorithms", "error")
		json["success"] shouldBe JsonPrimitive(true)
		json["error"] shouldBe JsonNull
		val algorithms = json["algorithms"]!!.jsonArray.associateBy { it.jsonObject["name"]!!.jsonPrimitive.content }
		algorithms.keys shouldBe EncryptionAlgorithm.entries.map { it.name }.toSet()
		algorithms["DSA"] shouldBe buildJsonObject {
			put("name", "DSA")
			put("description", EncryptionAlgorithm.DSA.description)
			put("notes", EncryptionAlgorithm.DSA.notes)
			put("hasFixedHashAlgorithm", false)
			putJsonArray("compatibleHashAlgorithms") {
				listOf("SHA256", "SHA384", "SHA512", "SHA3_256", "SHA3_384", "SHA3_512").forEach { add(it) }
			}
		}
		algorithms["EDDSA"]!!.jsonObject["hasFixedHashAlgorithm"] shouldBe JsonPrimitive(true)
		algorithms["EDDSA"]!!.jsonObject["compatibleHashAlgorithms"] shouldBe JsonArray(emptyList())
		algorithms["RSA"]!!.jsonObject["notes"] shouldBe JsonNull
	}
})
