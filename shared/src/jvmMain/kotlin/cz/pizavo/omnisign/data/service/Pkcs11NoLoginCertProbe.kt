package cz.pizavo.omnisign.data.service

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.security.KeyStore
import java.security.Security
import java.security.cert.X509Certificate
import javax.security.auth.callback.CallbackHandler
import javax.security.auth.callback.UnsupportedCallbackException

/**
 * "Route A" experiment: try to enumerate a PKCS#11 token's certificates through a
 * SunPKCS#11 [KeyStore] **without** sending the PIN and without calling `C_Login`.
 *
 * The point is to learn, against a real token, whether the signing certificate is a
 * public object readable before authentication.  If it is, OmniSign could list
 * certificates the way Adobe does — no PIN to look, PIN spent only on the signature —
 * instead of routing enumeration through the PIN-protected DSS `Pkcs11SignatureToken`.
 *
 * SunPKCS#11's key store logs in to a token that requires a login (`CKF_LOGIN_REQUIRED`)
 * whenever it loads: `KeyStore.load(null, null)` asks no one for the PIN and fails on such a
 * token, and on one that takes its PIN on its own pad (`CKF_PROTECTED_AUTHENTICATION_PATH`) it
 * calls `C_Login` with no PIN, which starts the pad's prompt.  The probe therefore loads the key
 * store with a PIN callback that refuses every request, and configures the provider with
 * `keyStoreCompatibilityMode=false`, under which SunPKCS#11 refuses any callback for a pad token
 * before it logs in.  A token that requires a login is then reported as needing one, as the
 * callback was asked for its PIN; a pad token is reported with SunPKCS#11's refusal, even one that
 * requires no login, as the key store cannot tell which before it logs in; and only a token that
 * requires no login is listed.  The out-of-process scan of
 * [Pkcs11DiagnosticsReport.rawNoLoginCertificates] reads the public certificates of every token.
 *
 * This deliberately loads SunPKCS#11 **in-process**, which is exactly what a production
 * Route A would do; it does not introduce a second native PKCS#11 consumer, so it does
 * not regress the cohabitation contract that made SunPKCS#11 the sole in-process
 * consumer.  A grossly broken middleware could still hard-crash the JVM on `load`
 * (the reason production discovery probes out-of-process); for an explicit, user-invoked
 * diagnostic against a known-good token that risk is accepted.  Everything catchable is
 * caught — the probe never throws and never blocks on input.
 *
 * Stateless; safe to register as a Koin singleton and call concurrently for distinct
 * tokens (each call builds its own provider instance and never mutates global
 * [Security] state).
 *
 * @property openKeyStore Opens the key store of the provider that the inline SunPKCS#11
 *   configuration it is given describes, or returns `null` when the JDK has no SunPKCS#11
 *   provider.
 */
class Pkcs11NoLoginCertProbe(
	private val openKeyStore: (String) -> KeyStore? = { config ->
		Security.getProvider("SunPKCS11")?.configure(config)?.let { KeyStore.getInstance("PKCS11", it) }
	},
) {

	/**
	 * Configure a SunPKCS#11 provider for [libraryPath] (pinned to [slotId] when known)
	 * and enumerate its [KeyStore] aliases without authenticating.
	 *
	 * @param tokenName Display name of the token, used only for the provider name and logs.
	 * @param libraryPath Absolute path to the PKCS#11 module.
	 * @param slotId Slot to pin the provider to, or `null` to use SunPKCS#11's default
	 *   slot selection.
	 * @return A populated [Pkcs11DiagnosticsReport.NoLoginEnumeration]; `loaded = false`
	 *   with a reason in `error` when the no-login path is not viable on this token.
	 */
	fun enumerate(
		tokenName: String,
		libraryPath: String,
		slotId: Long?,
	): Pkcs11DiagnosticsReport.NoLoginEnumeration {
		/** The result for this token when it was not enumerated, for the given [reason]. */
		fun notLoaded(reason: String) = Pkcs11DiagnosticsReport.NoLoginEnumeration(
			tokenName = tokenName,
			libraryPath = libraryPath,
			slotId = slotId,
			loaded = false,
			error = reason,
			entries = emptyList(),
		)

		if (!File(libraryPath).isFile) return notLoaded("library not found: $libraryPath")

		var pinRequested = false
		val refusePin = CallbackHandler { callbacks ->
			pinRequested = true
			throw UnsupportedCallbackException(callbacks.firstOrNull(), "No PIN is given to a no-login enumeration")
		}
		return try {
			val keyStore = openKeyStore(buildInlineConfig(tokenName, libraryPath, slotId))
				?: return notLoaded("SunPKCS11 provider unavailable in this JDK")
			keyStore.load(KeyStore.LoadStoreParameter { KeyStore.CallbackHandlerProtection(refusePin) })

			val entries = keyStore.aliases().toList().map { alias ->
				val cert = runCatching { keyStore.getCertificate(alias) }.getOrNull() as? X509Certificate
				Pkcs11DiagnosticsReport.NoLoginEntry(
					alias = alias,
					isKeyEntry = runCatching { keyStore.isKeyEntry(alias) }.getOrDefault(false),
					isCertificateEntry = runCatching { keyStore.isCertificateEntry(alias) }.getOrDefault(false),
					subjectDN = cert?.subjectX500Principal?.name,
					issuerDN = cert?.issuerX500Principal?.name,
					serialNumber = cert?.serialNumber?.toString(),
				)
			}
			Pkcs11DiagnosticsReport.NoLoginEnumeration(
				tokenName = tokenName,
				libraryPath = libraryPath,
				slotId = slotId,
				loaded = true,
				error = null,
				entries = entries,
			)
		} catch (t: Throwable) {
			logger.debug(t) { "No-login PKCS#11 enumeration failed for '$tokenName' ($libraryPath)" }
			notLoaded(if (pinRequested) LOGIN_REQUIRED else describeFailure(t))
		}
	}

	/**
	 * Flatten a throwable's cause chain into a single readable string.
	 *
	 * SunPKCS#11's `KeyStore` rethrows the underlying PKCS#11 failure as a generic
	 * `IOException("load failed", cause)`, so the actionable detail (the
	 * `sun.security.pkcs11.wrapper.PKCS11Exception` and its `CKR_*` code) is only in
	 * the cause.  The chain is bounded to guard against self-referential causes.
	 */
	private fun describeFailure(t: Throwable): String =
		generateSequence<Throwable>(t) { it.cause?.takeIf { c -> c !== it } }
			.take(MAX_CAUSE_DEPTH)
			.joinToString(" ← ") { e ->
				val type = e::class.simpleName ?: e::class.java.name
				val message = e.message?.trim()?.ifBlank { null } ?: "(no message)"
				"$type: $message"
			}

	/**
	 * Build the SunPKCS#11 inline configuration string (leading `--` marks it as literal
	 * config text rather than a file path).  The provider name is salted with the library
	 * path hash so distinct tokens never collide on the SunPKCS#11 provider name, and
	 * `keyStoreCompatibilityMode=false` makes the key store refuse the PIN callback of a token
	 * that takes its PIN on its own pad, where it would otherwise call `C_Login` with no PIN.
	 *
	 * The library path is a quoted value ([quotedConfigValue]), as DSS writes it.  Unquoted,
	 * SunPKCS#11 takes only ASCII letters, digits and the characters `:` `.` `_` `-` `/` `\` `$`
	 * `*` `+` `~` `{` `}` as part of it, reads `#` as the start of a comment, and refuses any other
	 * character, such as the brackets of `Program Files (x86)` or a letter like `á`.
	 */
	internal fun buildInlineConfig(tokenName: String, libraryPath: String, slotId: Long?): String {
		val sanitized = tokenName.replace(Regex("[^A-Za-z0-9_-]"), "_").take(MAX_NAME_CHARS)
		val salt = libraryPath.hashCode().toUInt().toString(RADIX_HEX)
		return buildString {
			append("--name=OmniSignNoLogin-").append(sanitized).append('-').append(salt).append('\n')
			append("library=").append(quotedConfigValue(libraryPath)).append('\n')
			if (slotId != null) append("slot=").append(slotId).append('\n')
			append("keyStoreCompatibilityMode=false\n")
		}
	}

	/**
	 * [value] in double quotes, as a value of a SunPKCS#11 configuration, with each backslash,
	 * double quote, line feed and carriage return in it written as an octal escape, such as
	 * `\134` for a backslash, which the quoted value reads back as that character.
	 *
	 * A backslash is not written as `\\`: SunPKCS#11 reads an inline configuration only after
	 * turning each `\n` in its text into a line break, so the `\\n` of a Windows path such as
	 * `C:\Program Files\nCipher` would end the value there.
	 */
	private fun quotedConfigValue(value: String): String = buildString {
		append('"')
		value.forEach { char ->
			if (char in CONFIG_ESCAPED_CHARS) {
				append('\\').append(char.code.toString(RADIX_OCTAL).padStart(OCTAL_ESCAPE_DIGITS, '0'))
			} else {
				append(char)
			}
		}
		append('"')
	}

	private companion object {
		val logger = KotlinLogging.logger {}
		const val MAX_NAME_CHARS = 40
		const val RADIX_HEX = 16
		const val RADIX_OCTAL = 8
		const val OCTAL_ESCAPE_DIGITS = 3
		const val MAX_CAUSE_DEPTH = 8

		/**
		 * The characters [quotedConfigValue] writes as octal escapes: backslash, double quote, line
		 * feed and carriage return.
		 */
		const val CONFIG_ESCAPED_CHARS = "\\\"\n\r"

		/**
		 * Why a token whose key store asked for the PIN was not enumerated.
		 */
		const val LOGIN_REQUIRED = "the token requires a login (CKF_LOGIN_REQUIRED) before SunPKCS11's KeyStore " +
			"lists anything; it asked for the PIN, and none was given"
	}
}
