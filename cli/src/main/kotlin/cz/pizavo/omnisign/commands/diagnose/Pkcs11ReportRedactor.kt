package cz.pizavo.omnisign.commands.diagnose

import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.Candidate
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.Identity
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.NoLoginEnumeration
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.P11KitTruth
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.RawNoLoginCertScan
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.TokenSummary
import java.net.URLDecoder

/**
 * Hides, in a [Pkcs11DiagnosticsReport], what could identify the person who runs the diagnostic or their card, so that
 * the printed report can go into a public bug report.
 *
 * The subjects, serial numbers, `CKA_ID`s and labels of certificates, and the labels and serial numbers of tokens, a
 * PKCS#11 token's id included, become numbered placeholders such as `[subject 1]`. Equal values share a placeholder,
 * so the report still shows which entries belong together. A certificate's issuer is kept, since it names the
 * certificate authority, unless the certificate is self-signed and the issuer is therefore its holder. In the `p11-kit`
 * listings, the value of each `token:` and `serial-number:` line and each `token=` and `serial=` attribute of a
 * PKCS#11 URI is replaced the same way. The free text of the report, the rest of those listings, a probe's error
 * output and the error of a failed enumeration, has every value a placeholder replaces elsewhere replaced as well. The
 * user's home folder becomes `~` wherever a path starts with it, whatever its case and whichever separators the path
 * uses. Library names, reader names, slots and timings are kept.
 *
 * @param homeDirectory The home folder to hide; one of fewer than two folder names, such as a drive or the root,
 *   hides nothing.
 */
class Pkcs11ReportRedactor(homeDirectory: String = System.getProperty("user.home").orEmpty()) {
	private val home: Regex? = homeDirectory.trimEnd('/', '\\').split('/', '\\')
		.takeIf { names -> names.count { it.isNotEmpty() } >= MIN_HOME_NAMES }
		?.let { names ->
			val pattern = names.joinToString(SEPARATOR) { Regex.escape(it) } + NOT_FOLLOWED_BY_A_NAME_CHARACTER
			Regex(pattern, RegexOption.IGNORE_CASE)
		}

	/**
	 * A copy of [report] with the values the class description names replaced. Each call numbers its placeholders
	 * afresh.
	 */
	fun redact(report: Pkcs11DiagnosticsReport): Pkcs11DiagnosticsReport {
		val placeholders = Placeholders()
		val layers = report.candidatesByLayer
		val structured = report.copy(
			environment = report.environment.copy(javaHome = hideHome(report.environment.javaHome)),
			candidatesByLayer = layers.copy(
				osNative = layers.osNative.map(::candidate),
				dropDir = layers.dropDir.map(::candidate),
				userSupplied = layers.userSupplied.map(::candidate),
			),
			mergedCandidates = report.mergedCandidates.map(::candidate),
			probes = report.probes.map { probe ->
				probe.copy(
					path = hideHome(probe.path),
					identities = probe.identities.map { identity(it, placeholders) },
				)
			},
			tokens = report.tokens.map { token(it, placeholders) },
			noLoginEnumeration = report.noLoginEnumeration.map { noLogin(it, placeholders) },
			rawNoLoginCertificates = report.rawNoLoginCertificates.map { rawScan(it, placeholders) },
		)
		return structured.copy(
			p11Kit = report.p11Kit?.let { p11Kit(it, placeholders) },
			probes = structured.probes.map { probe ->
				probe.copy(stderrSnippet = probe.stderrSnippet?.let { freeText(it, placeholders) })
			},
			noLoginEnumeration = structured.noLoginEnumeration.map { result ->
				result.copy(error = result.error?.let { freeText(it, placeholders) })
			},
		)
	}

	/**
	 * [text] with the home folder replaced by `~` wherever it occurs.
	 */
	private fun hideHome(text: String): String = home?.replace(text) { HOME } ?: text

	/**
	 * [candidate] with the home folder in its path replaced.
	 */
	private fun candidate(candidate: Candidate): Candidate = candidate.copy(path = hideHome(candidate.path))

	/**
	 * [identity] with its token's label and serial number replaced.
	 */
	private fun identity(identity: Identity, placeholders: Placeholders): Identity = identity.copy(
		label = placeholders.of(TOKEN, identity.label),
		serialNumber = placeholders.of(TOKEN_SERIAL, identity.serialNumber),
	)

	/**
	 * [token] with its label, the serial number its id carries and the home folder in its path replaced.
	 */
	private fun token(token: TokenSummary, placeholders: Placeholders): TokenSummary = token.copy(
		id = if (token.id.startsWith(PKCS11_TOKEN_ID_PREFIX)) {
			PKCS11_TOKEN_ID_PREFIX + placeholders.of(TOKEN_SERIAL, token.id.removePrefix(PKCS11_TOKEN_ID_PREFIX))
		} else {
			hideHome(token.id)
		},
		name = placeholders.of(TOKEN, token.name),
		path = token.path?.let(::hideHome),
	)

	/**
	 * [result] with its token's label, the identifying values of its certificates and the home folder in its library
	 * path replaced.
	 */
	private fun noLogin(result: NoLoginEnumeration, placeholders: Placeholders): NoLoginEnumeration = result.copy(
		tokenName = placeholders.of(TOKEN, result.tokenName),
		libraryPath = hideHome(result.libraryPath),
		entries = result.entries.map { entry ->
			entry.copy(
				alias = placeholders.of(LABEL, entry.alias),
				subjectDN = entry.subjectDN?.let { placeholders.of(SUBJECT, it) },
				issuerDN = entry.issuerDN?.let { issuer(it, entry.subjectDN, placeholders) },
				serialNumber = entry.serialNumber?.let { placeholders.of(CERTIFICATE_SERIAL, it) },
			)
		},
	)

	/**
	 * [scan] with the identifying values of its certificates and the home folder in its library path replaced.
	 */
	private fun rawScan(scan: RawNoLoginCertScan, placeholders: Placeholders): RawNoLoginCertScan = scan.copy(
		libraryPath = hideHome(scan.libraryPath),
		certificates = scan.certificates.map { certificate ->
			certificate.copy(
				subjectDN = placeholders.of(SUBJECT, certificate.subjectDN),
				issuerDN = issuer(certificate.issuerDN, certificate.subjectDN, placeholders),
				serialNumber = placeholders.of(CERTIFICATE_SERIAL, certificate.serialNumber),
				ckaId = placeholders.of(CKA_ID, certificate.ckaId),
				label = placeholders.of(LABEL, certificate.label),
			)
		},
	)

	/**
	 * The issuer to print: [issuer] itself, which names the certificate authority, or the placeholder of [subject]
	 * when the two are the same, as in a self-signed certificate, whose issuer is its holder.
	 */
	private fun issuer(issuer: String, subject: String?, placeholders: Placeholders): String =
		if (subject != null && issuer.trim() == subject.trim()) placeholders.of(SUBJECT, issuer) else issuer

	/**
	 * [truth] with the labels and serial numbers of the tokens its listings name, and the home folder, replaced.
	 */
	private fun p11Kit(truth: P11KitTruth, placeholders: Placeholders): P11KitTruth = truth.copy(
		pkgConfigProxyPath = truth.pkgConfigProxyPath?.let(::hideHome),
		listModulesOutput = truth.listModulesOutput?.let { p11KitListing(it, placeholders) },
		listTokensOutput = truth.listTokensOutput?.let { p11KitListing(it, placeholders) },
	)

	/**
	 * A `p11-kit` listing with the value of each `token:` and `serial-number:` line, and of each `token=` and
	 * `serial=` attribute of a PKCS#11 URI, replaced, and every other line treated as [freeText].
	 */
	private fun p11KitListing(text: String, placeholders: Placeholders): String =
		text.lines().joinToString("\n") { line ->
			val field = P11KIT_TOKEN_FIELD.matchEntire(line)
			when {
				field != null -> {
					val (indent, name, value) = field.destructured
					"$indent$name: ${placeholders.of(kindOf(name), value)}"
				}

				PKCS11_URI_TOKEN_ATTRIBUTE.containsMatchIn(line) -> hideHome(
					PKCS11_URI_TOKEN_ATTRIBUTE.replace(line) { match ->
						val (name, value) = match.destructured
						"$name=${placeholders.of(kindOf(name), percentDecoded(value))}"
					},
				)

				else -> freeText(line, placeholders)
			}
		}

	/**
	 * The kind of placeholder the `p11-kit` field or URI attribute named [name] takes: a token's label for `token`,
	 * its serial number otherwise.
	 */
	private fun kindOf(name: String): String = if (name == "token") TOKEN else TOKEN_SERIAL

	/**
	 * [value] of a PKCS#11 URI attribute with its percent-encoding undone, or as it is when that encoding is broken,
	 * so that it gets the placeholder its plain form gets elsewhere.
	 */
	private fun percentDecoded(value: String): String =
		runCatching { URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8) }.getOrDefault(value)

	/**
	 * Free [text] with every value a placeholder stands for replaced by it, and the home folder by `~`.
	 */
	private fun freeText(text: String, placeholders: Placeholders): String = hideHome(placeholders.scrub(text))

	/**
	 * The placeholders of one report: the first value of a kind becomes `[kind 1]`, the next different one
	 * `[kind 2]`, and so on.
	 */
	private class Placeholders {
		private val byKind = mutableMapOf<String, MutableMap<String, String>>()

		/**
		 * The placeholder of [value] as a [kind], or [value] itself when it is blank, since a blank value identifies
		 * nothing and its absence is worth seeing.
		 */
		fun of(kind: String, value: String): String {
			if (value.isBlank()) return value
			val ofKind = byKind.getOrPut(kind) { mutableMapOf() }
			return ofKind.getOrPut(value.trim()) { "[$kind ${ofKind.size + 1}]" }
		}

		/**
		 * [text] with every value a placeholder stands for replaced by it, in one pass that prefers the longer of two
		 * overlapping values. A value shorter than [MIN_SCRUBBED_LENGTH] characters is left alone, since in free text
		 * it would mostly match something else.
		 */
		fun scrub(text: String): String {
			val replacements = byKind.values.flatMap { it.entries }
				.filter { it.key.length >= MIN_SCRUBBED_LENGTH }
				.associate { it.key to it.value }
			if (replacements.isEmpty()) return text
			val longestFirst = replacements.keys.sortedByDescending { it.length }
			val values = Regex(longestFirst.joinToString("|") { Regex.escape(it) })
			return values.replace(text) { replacements.getValue(it.value) }
		}
	}

	private companion object {
		const val TOKEN = "token"
		const val TOKEN_SERIAL = "token serial"
		const val SUBJECT = "subject"
		const val CERTIFICATE_SERIAL = "certificate serial"
		const val CKA_ID = "CKA_ID"
		const val LABEL = "label"
		const val HOME = "~"
		const val PKCS11_TOKEN_ID_PREFIX = "pkcs11-"
		const val MIN_HOME_NAMES = 2
		const val MIN_SCRUBBED_LENGTH = 4
		const val SEPARATOR = """[\\/]"""
		const val NOT_FOLLOWED_BY_A_NAME_CHARACTER = """(?![\p{L}\p{N}_-])"""
		val P11KIT_TOKEN_FIELD = Regex("""(\s*)(token|serial-number):\s*(.*)""")
		val PKCS11_URI_TOKEN_ATTRIBUTE = Regex("""\b(token|serial)=([^;\s]*)""")
	}
}
