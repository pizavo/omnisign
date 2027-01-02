package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.lumo.components.TriToggleState
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.lang.reflect.Modifier
import kotlin.time.Instant

/**
 * Verifies [ProfileEditState.toProfileConfig], with which the profile editor saves only what the user changed, for
 * each setting there is: a table holds a change of the user and one of another program to each of them. A test goes
 * through the properties of [ProfileEditState] and fails for one that the table lacks, so that a setting added later
 * has to be given its place in [ProfileEditState.putOnto] too.
 */
class ProfileEditStatePutOntoTest : FunSpec({

	/**
	 * A setting that the user and another program both change.
	 *
	 * @property name What the setting is, for the message of a failure.
	 * @property mine The change the user makes in the form.
	 * @property theirs The change another program makes to the stored profile.
	 * @property saved What a save with the user's change makes of the stored profile once both changed it.
	 */
	class Setting(
		val name: String,
		val mine: (ProfileEditState) -> ProfileEditState,
		val theirs: (ProfileConfig) -> ProfileConfig = { it },
		val saved: (ProfileConfig) -> ProfileConfig = { it },
	)

	/** This profile with its validation settings changed by [change]. */
	fun ProfileConfig.validation(change: ValidationConfig.() -> ValidationConfig) =
		copy(validation = (validation ?: ValidationConfig()).change())

	/** A trusted list whose host is there to be changed. */
	fun list(name: String, host: String = "example.com") = CustomTrustedListConfig(name, "https://$host/$name.xml")

	val server = TimestampServerConfig(
		url = "https://tsa.example.com",
		username = "alice",
		credentialKey = TimestampServerConfig.credentialKeyFor("https://tsa.example.com", "alice"),
		timeout = 5_000,
	)
	val otherServer = TimestampServerConfig(
		url = "https://tsa.example.org",
		username = "bob",
		credentialKey = TimestampServerConfig.credentialKeyFor("https://tsa.example.org", "bob"),
		timeout = 7_000,
		hashAlgorithm = HashAlgorithm.SHA384,
	)
	val loaded = ProfileConfig(
		name = "work",
		description = "loaded",
		timestampServer = server,
		disabledHashAlgorithms = setOf(HashAlgorithm.WHIRLPOOL, HashAlgorithm.RIPEMD160),
		disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA, EncryptionAlgorithm.PLAIN_ECDSA),
		validation = ValidationConfig(customTrustedLists = listOf(list("a"), list("b"), list("c"))),
	)
	val form = ProfileEditState.from(loaded)

	/** A setting in which the user changes the timestamp server or the login, and another program all of it. */
	fun server(name: String, saved: TimestampServerConfig?, mine: (ProfileEditState) -> ProfileEditState) =
		Setting(name, mine, { it.copy(timestampServer = otherServer) }, { it.copy(timestampServer = saved) })

	/** A setting that only the form has, as no profile holds it. */
	fun formOnly(name: String, mine: (ProfileEditState) -> ProfileEditState) = Setting(name, mine)

	val staged = PendingTrustedCert(
		source = "ca.pem",
		type = TrustedCertificateType.CA,
		bytes = byteArrayOf(1),
		fingerprint = "sha256-new",
		subjectDN = "CN=new",
		notAfter = Instant.parse("2030-01-01T00:00:00Z"),
	)

	val settings = listOf(
		Setting(
			"the description",
			mine = { it.copy(description = "mine") },
			theirs = { it.copy(description = "theirs") },
			saved = { it.copy(description = "mine") },
		),
		Setting(
			"the hash algorithm",
			mine = { it.copy(hashAlgorithm = HashAlgorithm.SHA512) },
			theirs = { it.copy(hashAlgorithm = HashAlgorithm.SHA384) },
			saved = { it.copy(hashAlgorithm = HashAlgorithm.SHA512) },
		),
		Setting(
			"the encryption algorithm",
			mine = { it.copy(encryptionAlgorithm = EncryptionAlgorithm.ECDSA) },
			theirs = { it.copy(encryptionAlgorithm = EncryptionAlgorithm.RSA) },
			saved = { it.copy(encryptionAlgorithm = EncryptionAlgorithm.ECDSA) },
		),
		Setting(
			"the signature timestamp",
			mine = { it.copy(signatureTimestampOverride = TriToggleState.ENABLED) },
			theirs = { it.copy(signatureLevel = SignatureLevel.PADES_BASELINE_T) },
			saved = { it.copy(signatureLevel = SignatureLevel.PADES_BASELINE_LT) },
		),
		Setting(
			"the archival timestamp",
			mine = { it.copy(archivalTimestampOverride = TriToggleState.ENABLED) },
			theirs = { it.copy(signatureLevel = SignatureLevel.PADES_BASELINE_T) },
			saved = { it.copy(signatureLevel = SignatureLevel.PADES_BASELINE_LTA) },
		),
		Setting(
			"both timestamps",
			mine = {
				it.copy(
					signatureTimestampOverride = TriToggleState.ENABLED,
					archivalTimestampOverride = TriToggleState.DISABLED,
				)
			},
			theirs = { it.copy(signatureLevel = SignatureLevel.PADES_BASELINE_T) },
			saved = { it.copy(signatureLevel = SignatureLevel.PADES_BASELINE_LT) },
		),
		Setting(
			"the alert for the EU list",
			mine = { it.copy(alertIfNotEuLotlOverride = TriToggleState.ENABLED) },
			theirs = { it.validation { copy(alertIfNotEuLotl = false) } },
			saved = { it.validation { copy(alertIfNotEuLotl = true) } },
		),
		Setting(
			"expired certificates",
			mine = { it.copy(allowExpiredCertificateOverride = TriToggleState.ENABLED) },
			theirs = { it.validation { copy(allowExpiredCertificate = false) } },
			saved = { it.validation { copy(allowExpiredCertificate = true) } },
		),
		server("whether there is a timestamp server", saved = null) { it.copy(timestampEnabled = false) },
		server("the timestamp server's URL", server.copy(url = "https://tsa.example.net", credentialKey = null)) {
			it.copy(timestampUrl = "https://tsa.example.net")
		},
		server("the timestamp server's username", server.copy(username = "carol")) {
			it.copy(timestampUsername = "carol")
		},
		server("the timestamp server's password", server) { it.copy(timestampPassword = Sensitive("secret")) },
		server("the timestamp server's timeout", otherServer.copy(timeout = 9_000)) {
			it.copy(timestampTimeout = "9000")
		},
		server("the timestamp server's hash algorithm", otherServer.copy(hashAlgorithm = HashAlgorithm.SHA256)) {
			it.copy(timestampHashAlgorithm = HashAlgorithm.SHA256)
		},
		formOnly("whether a password is stored") { it.copy(hasStoredPassword = true) },
		Setting(
			"the disabled hash algorithms",
			mine = { it.copy(disabledHashAlgorithms = setOf(HashAlgorithm.RIPEMD160, HashAlgorithm.SHA3_256)) },
			theirs = { it.copy(disabledHashAlgorithms = it.disabledHashAlgorithms + HashAlgorithm.SHA3_384) },
			saved = {
				it.copy(
					disabledHashAlgorithms =
						setOf(HashAlgorithm.RIPEMD160, HashAlgorithm.SHA3_256, HashAlgorithm.SHA3_384),
				)
			},
		),
		Setting(
			"the disabled encryption algorithms",
			mine = { it.copy(disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA)) },
			theirs = {
				it.copy(
					disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.PLAIN_ECDSA, EncryptionAlgorithm.EDDSA),
				)
			},
			saved = { it.copy(disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.EDDSA)) },
		),
		Setting(
			"the trusted lists",
			mine = { it.copy(customTrustedLists = listOf(list("b", "mine.example"), list("c"), list("d"))) },
			theirs = {
				it.validation {
					copy(customTrustedLists = listOf(list("a"), list("b", "theirs"), list("c", "theirs"), list("e")))
				}
			},
			saved = {
				it.validation {
					copy(
						customTrustedLists =
							listOf(list("b", "mine.example"), list("c", "theirs"), list("e"), list("d")),
					)
				}
			},
		),
		formOnly("the certificates staged to be added") { it.copy(pendingTrustedCertAdds = listOf(staged)) },
		formOnly("the certificates staged to be removed") { it.copy(pendingTrustedCertRemovals = setOf("sha256-old")) },
	)

	val noSettings = listOf<(ProfileEditState) -> ProfileEditState>(
		{ it.copy(loadedProfile = null) },
		{
			it.copy(
				trustedCertificates = listOf(
					TrustedCertificate(
						fingerprint = "sha256-ca",
						subjectDN = "CN=ca",
						notBefore = Instant.parse("2024-01-01T00:00:00Z"),
						notAfter = Instant.parse("2030-01-01T00:00:00Z"),
						type = TrustedCertificateType.CA,
					),
				),
			)
		},
		{ it.copy(trustedCertsAvailable = false) },
		{ it.copy(trustedCertsReadError = LocalizableText.Literal("unreadable")) },
		{ it.copy(trustedCertAddError = TrustedCertAddError.AlreadyTrusted) },
		{ it.copy(saving = true) },
		{ it.copy(error = ProfileError.TsaPasswordNotKept) },
		{ it.copy(tlAddError = "no list") },
	)

	val fields = ProfileEditState::class.java.declaredFields
		.filterNot { Modifier.isStatic(it.modifiers) }
		.onEach { it.isAccessible = true }

	/** The names of the properties in which [changed] differs from the form that was loaded. */
	fun changedIn(changed: ProfileEditState): Set<String> =
		fields.filter { it.get(changed) != it.get(form) }.map { it.name }.toSet()

	/** What saving [changed] over [stored] writes, with a global level of B-B. */
	fun saved(changed: ProfileEditState, stored: ProfileConfig?) =
		changed.toProfileConfig(SignatureLevel.PADES_BASELINE_B, stored)

	/** The stored profile once another program changed every setting of the table, and one the form does not show. */
	val changedByOthers = settings.fold(loaded) { profile, setting -> setting.theirs(profile) }
		.copy(ocsp = OcspConfig(timeout = 99))

	test("every property of the form is a setting of the table or no setting at all") {
		for (setting in settings) {
			withClue(setting.name) { setting.mine(form).contentEquals(form) shouldBe false }
		}
		for (change in noSettings) {
			withClue(changedIn(change(form)).joinToString()) { change(form).contentEquals(form) shouldBe true }
		}

		val known = settings.flatMap { changedIn(it.mine(form)) } + noSettings.flatMap { changedIn(it(form)) } +
			"profileName"
		(fields.map { it.name } - known.toSet()).shouldBeEmpty()
	}

	test("a setting the user left alone is saved as it is stored by then") {
		for (setting in settings) {
			withClue(setting.name) { saved(form, setting.theirs(loaded)) shouldBe setting.theirs(loaded) }
		}
		saved(form, changedByOthers) shouldBe changedByOthers
	}

	test("a setting the user changed is saved as in the form, with every other one as it is stored by then") {
		for (setting in settings) {
			withClue(setting.name) {
				saved(setting.mine(form), changedByOthers) shouldBe setting.saved(changedByOthers)
			}
		}
	}

	test("the form once it is put onto a stored profile shows that profile with the user's changes") {
		for (setting in settings) {
			val changed = setting.mine(form)
			withClue(setting.name) {
				val put = changed.putOnto(stored = ProfileEditState.from(changedByOthers), loaded = form)
				put.toProfileConfig(SignatureLevel.PADES_BASELINE_B) shouldBe setting.saved(changedByOthers)
				put.hasStoredPassword shouldBe changed.hasStoredPassword
				put.pendingTrustedCertAdds shouldBe changed.pendingTrustedCertAdds
				put.pendingTrustedCertRemovals shouldBe changed.pendingTrustedCertRemovals
			}
		}
	}

	test("a login entered for the timestamp server keeps the timeout and the hash another program gave it") {
		val tuned = server.copy(timeout = 7_000, hashAlgorithm = HashAlgorithm.SHA256)

		saved(form.copy(timestampUsername = "carol"), loaded.copy(timestampServer = tuned)) shouldBe
			loaded.copy(timestampServer = tuned.copy(username = "carol"))
	}

	test("a form without the profile it was loaded from, or without a stored one, is saved as it is") {
		val changed = form.copy(description = "mine", loadedProfile = null)

		saved(changed, changedByOthers) shouldBe loaded.copy(
			description = "mine",
			ocsp = OcspConfig(timeout = 99),
			timestampServer = server.copy(credentialKey = null),
		)
		saved(form.copy(description = "mine"), null) shouldBe loaded.copy(description = "mine")
	}
})
