package cz.pizavo.omnisign.extensions

import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.terminal.YesNoPrompt
import com.github.ajalt.mordant.terminal.prompt
import cz.pizavo.omnisign.domain.model.config.TrustedListAddress
import java.io.File

/**
 * Prompt for a required non-blank string, re-asking until input is provided.
 *
 * @throws InputEndedError when standard input ends before an answer is given.
 */
internal fun Terminal.promptRequired(text: String, hint: String? = null, default: String? = null): String {
	hint?.let { println("   $it") }
	
	while (true) {
		val answer = readAnswer(text, default = default)
		if (answer.isNotBlank()) return answer
		println("   ⚠️ This field is required.")
	}
}

/** Two letters, the form of an ISO 3166-1 alpha-2 code and of `EU`, which name the territory of a scheme. */
private val TERRITORY_CODE = Regex("[A-Za-z]{2}")

/**
 * Prompt for the territory of a trusted list scheme, re-asking until the answer, without the spaces around
 * it, is two letters: an ISO 3166-1 alpha-2 code, or `EU`.
 *
 * A name such as `Slovakia` is asked for again rather than cut to its first two letters, which would name
 * another country, here Sierra Leone, in the compiled list and in every address the territory is the
 * default country of.
 *
 * @param default The code a blank answer stands for.
 * @return The code in upper case.
 * @throws InputEndedError when standard input ends before a code is given.
 */
internal fun Terminal.promptTerritory(default: String): String {
	while (true) {
		val answer = readAnswer("Territory (ISO 3166-1 alpha-2, e.g. CZ)", default = default).trim()
		if (TERRITORY_CODE.matches(answer)) return answer.uppercase()
		println("   ⚠️ Enter the territory's two-letter code, such as CZ, SK or EU, rather than its name.")
	}
}

/**
 * Prompt for the postal and electronic address ETSI TS 119612 requires of both the scheme operator
 * and every trust service provider.
 *
 * Street, locality, country and the contact URI are re-asked until answered, because a trusted list
 * missing any of them cannot be compiled; state/province and postal code are genuinely optional in
 * the schema and may be skipped.
 *
 * @param defaultCountry Pre-filled country, normally the draft's scheme territory.
 * @return The collected address.
 * @throws InputEndedError when standard input ends before every part is answered.
 */
internal fun Terminal.promptAddress(defaultCountry: String? = null): TrustedListAddress =
	TrustedListAddress(
		streetAddress = promptRequired("  Street address"),
		locality = promptRequired("  Town or city"),
		countryName = promptRequired("  Country", default = defaultCountry),
		stateOrProvince = promptOptional("  State or province", hint = "(optional — press Enter to skip)"),
		postalCode = promptOptional("  Postal code", hint = "(optional — press Enter to skip)"),
		electronicAddress = promptRequired(
			"  Contact URI",
			hint = "e.g. mailto:info@example.org or https://example.org/contact"
		),
	)

/**
 * Prompt for an optional string; returns null when the user submits blank input.
 *
 * @throws InputEndedError when standard input ends before an answer, even a blank one, is given.
 */
internal fun Terminal.promptOptional(text: String, hint: String? = null): String? {
	hint?.let { println("   $it") }
	
	return readAnswer(text, default = "").takeIf { it.isNotBlank() }
}

/**
 * Display a numbered pick-list of [hints] and return the chosen URI.
 * Accepts either a list index or a custom URI typed in full.
 *
 * @throws InputEndedError when standard input ends before a valid answer is given.
 */
internal fun Terminal.promptUriWithHints(label: String, hints: List<Pair<String, String>>): String {
	println("\n   Common $label values (enter a number or type your own URI):")
	hints.forEachIndexed { i, (_, desc) -> println("   ${i + 1}. $desc") }
	println("   ──")
	
	while (true) {
		val input = readAnswer("   $label")
		val idx = input.trim().toIntOrNull()
		if (idx != null && idx in 1..hints.size) return hints[idx - 1].first
		if (input.startsWith("http")) return input.trim()
		
		println("   ⚠️ Enter a number from the list, or a full URI starting with http.")
	}
}

/**
 * Prompt for a certificate file path, validating existence and readability.
 *
 * @throws InputEndedError when standard input ends before the path of a readable file is given.
 */
internal fun Terminal.promptCertPath(): String {
	while (true) {
		val raw = readAnswer("   Certificate file (PEM or DER)")
		val file = File(raw.trim())
		if (file.exists() && file.isFile && file.canRead()) return file.absolutePath
		
		println("   ⚠️ File not found or not readable: ${file.absolutePath}")
	}
}

/**
 * Ask a yes/no question and return the boolean result, [default] for a blank answer.
 *
 * @throws InputEndedError when standard input ends before an answer, even a blank one, is given.
 */
internal fun Terminal.confirm(text: String, default: Boolean = false): Boolean =
	YesNoPrompt(text, this, default = default).ask() ?: throw InputEndedError()

/**
 * Ask [text] and return the answer as typed, or [default] for a blank one.
 *
 * Mordant answers a prompt with `null` once standard input has ended, whatever its default, and every
 * later prompt the same way, so a prompt that asked again would never stop.
 *
 * @throws InputEndedError when standard input has ended.
 */
private fun Terminal.readAnswer(text: String, default: String? = null): String =
	prompt(text, default = default) ?: throw InputEndedError()
