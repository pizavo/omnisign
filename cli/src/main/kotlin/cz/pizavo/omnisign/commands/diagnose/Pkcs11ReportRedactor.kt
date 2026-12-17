package cz.pizavo.omnisign.commands.diagnose

import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.Candidate
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.Identity
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.NoLoginEnumeration
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.P11KitTruth
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.ProbeOutcome
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.RawNoLoginCertScan
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.TokenSummary
import java.net.URLDecoder

/**
 * Hides, in a [Pkcs11DiagnosticsReport], what could identify the person who runs the diagnostic or their card, so that
 * the printed report can go into a public bug report.
 *
 * The subjects, serial numbers, `CKA_ID`s and labels of certificates, the labels and serial numbers of tokens, a
 * PKCS#11 token's id included, and the names the user gave libraries with `config pkcs11 add`, wherever such a
 * library appears, become numbered placeholders such as `[subject 1]`. Equal values share a placeholder, so the
 * report still shows which entries belong together. A certificate's issuer is kept, since it names the certificate
 * authority, unless the certificate is self-signed and the issuer is therefore its holder. In the `p11-kit` listings,
 * the value of each `token:` and `serial-number:` line and each `token=` and `serial=` attribute of a PKCS#11 URI is
 * replaced the same way. The free text of the report, the rest of those listings, a probe's error output and the
 * error of a failed enumeration, has every value a placeholder replaces elsewhere replaced as well, whatever its
 * case, apart from library names, which the user may have chosen from everyday words. The name of the provider a
 * failed enumeration names, which carries its token's label in another form, ends in that token's placeholder
 * instead. The user's home folder becomes `~` wherever a path starts with it, whatever its case and whichever
 * separators the path uses, doubled ones included, and the folder that `APPDATA`, `LOCALAPPDATA`, `TEMP` or `TMP`
 * names in the [environment] outside it, such as an `APPDATA` that a roaming profile keeps on a file server, becomes
 * the name of its variable, such as `%APPDATA%`. Elsewhere in a path, a Windows profile folder's 8.3 short name, such
 * as `JANANO~1`, in `Users`, `Documents and Settings` or a share of profiles or home folders, and the account name,
 * as in a folder a roaming profile redirects to a file server, become `[user]`. An account named like a system
 * folder, such as `root`, `user` or `app`, identifies no one and is kept, so that paths such as `/run/user` stay
 * readable. Free text has its folders hidden before its values, so that a value that is part of the account name
 * cannot keep it from being found. Other library names, reader names, slots and timings are kept.
 *
 * @param homeDirectory The home folder to hide; one of fewer than two folder names, such as a drive or the root,
 *   hides nothing.
 * @param userName The account name to hide where it is a folder name in a path; a blank one, or one named like a
 *   system folder, hides nothing.
 * @param environment Gives the value of an environment variable, or `null` for one that is not set. A folder it
 *   gives inside the home folder is shown as part of it, and one of fewer than two folder names hides nothing.
 */
class Pkcs11ReportRedactor(
	homeDirectory: String = System.getProperty("user.home").orEmpty(),
	userName: String = System.getProperty("user.name").orEmpty(),
	environment: (String) -> String? = System::getenv,
) {
	private val folders: List<Pair<Regex, String>> = run {
		val home = folderPattern(homeDirectory)
		val outsideHome = ENVIRONMENT_FOLDERS.mapNotNull { name ->
			val folder = environment(name) ?: return@mapNotNull null
			folderPattern(folder)
				?.takeUnless { home?.find(folder)?.range?.first == 0 }
				?.let { folder.length to (it to "%$name%") }
		}
		val all = outsideHome + listOfNotNull(home?.let { homeDirectory.length to (it to HOME) })
		all.sortedByDescending { it.first }.map { it.second }
	}

	private val accountName: Regex? = userName
		.takeIf { it.isNotBlank() && it.lowercase() !in SYSTEM_FOLDER_NAMES }
		?.let { name ->
			Regex(AFTER_A_SEPARATOR + Regex.escape(name) + NOT_FOLLOWED_BY_A_NAME_CHARACTER, RegexOption.IGNORE_CASE)
		}

	/**
	 * A copy of [report] with the values the class description names replaced. Each call numbers its placeholders
	 * afresh.
	 */
	fun redact(report: Pkcs11DiagnosticsReport): Pkcs11DiagnosticsReport {
		val placeholders = Placeholders()
		val layers = report.candidatesByLayer
		val own = layers.userSupplied.mapTo(HashSet()) { it.name.trim() to it.path }
		val structured = report.copy(
			environment = report.environment.copy(javaHome = hideFolders(report.environment.javaHome)),
			candidatesByLayer = layers.copy(
				osNative = layers.osNative.map { candidate(it, own, placeholders) },
				dropDir = layers.dropDir.map { candidate(it, own, placeholders) },
				userSupplied = layers.userSupplied.map { candidate(it, own, placeholders) },
			),
			mergedCandidates = report.mergedCandidates.map { candidate(it, own, placeholders) },
			probes = report.probes.map { probe(it, own, placeholders) },
			tokens = report.tokens.map { token(it, placeholders) },
			noLoginEnumeration = report.noLoginEnumeration.map { noLogin(it, placeholders) },
			rawNoLoginCertificates = report.rawNoLoginCertificates.map { rawScan(it, own, placeholders) },
		)
		return structured.copy(
			p11Kit = report.p11Kit?.let { p11Kit(it, placeholders) },
			probes = structured.probes.map { probeOutput(it, placeholders) },
			rawNoLoginCertificates = structured.rawNoLoginCertificates.map { scan ->
				scan.copy(probe = scan.probe?.let { probeOutput(it, placeholders) })
			},
			noLoginEnumeration = structured.noLoginEnumeration.map { result ->
				val error = result.error?.let { providerNameHidden(it, result.tokenName) }
				result.copy(error = error?.let { freeText(it, placeholders) })
			},
		)
	}

	/**
	 * [error] with the name of each SunPKCS11 provider the no-login enumeration creates, which carries its token's
	 * label with every character but an ASCII letter, a digit, `_` and `-` turned into `_`, and a hash of its
	 * library's path, ending in [token], the placeholder of that token, instead. The Java runtime prints that name
	 * when, for one, the token is gone by the time the enumeration opens it.
	 */
	private fun providerNameHidden(error: String, token: String): String =
		NO_LOGIN_PROVIDER_NAME.replace(error) { NO_LOGIN_PROVIDER_PREFIX + token }

	/**
	 * A pattern that finds [folder] at the start of a path, whatever its case and separators, but not as the start of
	 * a longer folder name, such as `jnovak.DOMAIN` or the short name `JNOVAK~1`; `null` for a folder of fewer than
	 * two names.
	 */
	private fun folderPattern(folder: String): Regex? = folder.trimEnd('/', '\\').split('/', '\\')
		.takeIf { names -> names.count { it.isNotEmpty() } >= MIN_FOLDER_NAMES }
		?.let { names ->
			val pattern = names.joinToString(SEPARATOR) { Regex.escape(it) } + AT_THE_END_OF_A_FOLDER_NAME
			Regex(pattern, RegexOption.IGNORE_CASE)
		}

	/**
	 * [text] with the home folder replaced by `~` and each folder of the environment by its variable, wherever it
	 * occurs, and then a Windows profile folder's 8.3 short name and the account name by `[user]`: the short name
	 * where it is a whole folder name in `Users`, `Documents and Settings` or a share of profiles or home folders, the
	 * account name where it is a folder name in a path or the part of one before a `.` or `~`, as in the profile
	 * folder `jnovak.DOMAIN`.
	 */
	private fun hideFolders(text: String): String {
		val withoutFolders = folders.fold(text) { hidden, (folder, name) -> folder.replace(hidden) { name } }
		val withoutShortNames = PROFILE_SHORT_NAME.replace(withoutFolders) { USER }
		return accountName?.replace(withoutShortNames) { USER } ?: withoutShortNames
	}

	/**
	 * [candidate] with the folders in its path replaced, and its name when the user gave it to this library, as one
	 * of the name and path pairs in [own] tells.
	 */
	private fun candidate(candidate: Candidate, own: Set<Pair<String, String>>, placeholders: Placeholders): Candidate =
		candidate.copy(
			name = libraryName(candidate.name, candidate.path, own, placeholders),
			path = hideFolders(candidate.path),
		)

	/**
	 * The placeholder of the library name [name] when the user gave it to the library at [path], as one of the name
	 * and path pairs in [own] tells, otherwise [name] itself, as one the library's file or the operating system gives
	 * identifies no one, even when the user gave another library the same name.
	 */
	private fun libraryName(
		name: String,
		path: String,
		own: Set<Pair<String, String>>,
		placeholders: Placeholders,
	): String = if ((name.trim() to path) in own) placeholders.of(LIBRARY, name) else name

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
			hideFolders(token.id)
		},
		name = placeholders.of(TOKEN, token.name),
		path = token.path?.let(::hideFolders),
	)

	/**
	 * [result] with its token's label, the identifying values of its certificates and the home folder in its library
	 * path replaced.
	 */
	private fun noLogin(result: NoLoginEnumeration, placeholders: Placeholders): NoLoginEnumeration = result.copy(
		tokenName = placeholders.of(TOKEN, result.tokenName),
		libraryPath = hideFolders(result.libraryPath),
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
	 * [probe] with the name the user gave its library, the home folder in its path and the labels and serial numbers
	 * of the tokens it found replaced; its error output is left to [probeOutput].
	 */
	private fun probe(probe: ProbeOutcome, own: Set<Pair<String, String>>, placeholders: Placeholders): ProbeOutcome =
		probe.copy(
			name = libraryName(probe.name, probe.path, own, placeholders),
			path = hideFolders(probe.path),
			identities = probe.identities.map { identity(it, placeholders) },
		)

	/**
	 * [probe] with the hidden values in its standard error and in the reason it could not start replaced, once the
	 * structured values have taken their placeholders.
	 */
	private fun probeOutput(probe: ProbeOutcome, placeholders: Placeholders): ProbeOutcome = probe.copy(
		stderrSnippet = probe.stderrSnippet?.let { freeText(it, placeholders) },
		failure = probe.failure?.let { freeText(it, placeholders) },
	)

	/**
	 * [scan] with the identifying values of its certificates, the home folder in its library path and what [probe]
	 * replaces in its `--certs` probe replaced.
	 */
	private fun rawScan(
		scan: RawNoLoginCertScan,
		own: Set<Pair<String, String>>,
		placeholders: Placeholders,
	): RawNoLoginCertScan = scan.copy(
		libraryPath = hideFolders(scan.libraryPath),
		probe = scan.probe?.let { probe(it, own, placeholders) },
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
		pkgConfigProxyPath = truth.pkgConfigProxyPath?.let(::hideFolders),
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

				PKCS11_URI_TOKEN_ATTRIBUTE.containsMatchIn(line) -> hideFolders(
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
	 * Free [text] with its folders hidden, and then every value a placeholder stands for replaced by it, in that order
	 * so that a value that is part of a folder's name, such as a token label that starts the account name, cannot
	 * break that name before it is hidden.
	 */
	private fun freeText(text: String, placeholders: Placeholders): String = placeholders.scrub(hideFolders(text))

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
		 * [text] with every value a placeholder stands for replaced by it, whatever its case, as tools print serial
		 * numbers and `CKA_ID`s in either, in one pass that prefers the longer of two overlapping values. A value
		 * shorter than [MIN_SCRUBBED_LENGTH] characters is left alone, since in free text it would mostly match
		 * something else, and so is a library name, which the user may have chosen from everyday words.
		 */
		fun scrub(text: String): String {
			val replacements = sortedMapOf<String, String>(String.CASE_INSENSITIVE_ORDER)
			byKind.filterKeys { it != LIBRARY }.values.flatMap { it.entries }
				.filter { it.key.length >= MIN_SCRUBBED_LENGTH }
				.forEach { replacements[it.key] = it.value }
			if (replacements.isEmpty()) return text
			val longestFirst = replacements.keys.sortedByDescending { it.length }
			val values = Regex(longestFirst.joinToString("|") { Regex.escape(it) }, RegexOption.IGNORE_CASE)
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
		const val LIBRARY = "library"
		const val HOME = "~"
		const val USER = "[user]"
		const val PKCS11_TOKEN_ID_PREFIX = "pkcs11-"
		const val NO_LOGIN_PROVIDER_PREFIX = "OmniSignNoLogin-"
		const val MIN_FOLDER_NAMES = 2
		const val MIN_SCRUBBED_LENGTH = 4
		const val SEPARATOR = """[\\/]+"""
		const val NOT_FOLLOWED_BY_A_NAME_CHARACTER = """(?![\p{L}\p{N}_-])"""
		const val AT_THE_END_OF_A_FOLDER_NAME = """(?![\p{L}\p{N}_~-]|\.[\p{L}\p{N}_~-])"""
		const val AFTER_A_SEPARATOR = """(?<=[\\/])"""
		val ENVIRONMENT_FOLDERS = listOf("APPDATA", "LOCALAPPDATA", "TEMP", "TMP")

		/**
		 * Account names that are also the names of folders in system paths, such as `/root`, `/run/user`, `/dev`, the
		 * `/app` of a Flatpak or a container image, `C:\Windows\System` or `C:\Windows\Temp`: such a name identifies
		 * no one, and hiding it would garble those paths.
		 */
		val SYSTEM_FOLDER_NAMES = setOf(
			"app", "bin", "boot", "dev", "etc", "home", "lib", "lib32", "lib64", "libexec", "local", "media", "mnt",
			"opt", "proc", "public", "root", "run", "sbin", "share", "snap", "srv", "sys", "system", "temp", "tmp",
			"user", "users", "usr", "var", "windows",
		)
		val PROFILE_SHORT_NAME = Regex(
			"""(?<=[\\/](?:(?:Users|Profiles?|Homes?)\$?|Documents and Settings|DOCUME~\d)[\\/]{1,2})""" +
				"""[^\\/\s~.]{1,6}~\d{1,6}(?:\.[^\\/\s~.]{1,3})?""" + NOT_FOLLOWED_BY_A_NAME_CHARACTER,
			RegexOption.IGNORE_CASE,
		)
		val P11KIT_TOKEN_FIELD = Regex("""(\s*)(token|serial-number):\s*(.*)""")
		val PKCS11_URI_TOKEN_ATTRIBUTE = Regex("""\b(token|serial)=([^;\s]*)""")
		val NO_LOGIN_PROVIDER_NAME = Regex(Regex.escape(NO_LOGIN_PROVIDER_PREFIX) + "[A-Za-z0-9_-]*")
	}
}
