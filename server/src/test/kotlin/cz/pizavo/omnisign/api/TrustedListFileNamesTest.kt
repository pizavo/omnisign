package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

/**
 * Verifies that [TrustedListFileNames] names the files of the configured trusted lists by their names
 * alone, in a warning with a key and in one already put into words, for the paths of Linux and of
 * Windows on either system, and that it changes nothing else.
 */
class TrustedListFileNamesTest : FunSpec({

	/** The configuration that trusts [lists]. */
	fun configWith(vararg lists: CustomTrustedListConfig): ResolvedConfig = ResolvedConfig.resolve(
		GlobalConfig(validation = ValidationConfig(customTrustedLists = lists.toList())),
		null,
		null,
	).getOrNull().shouldNotBeNull()

	/** A list called [name] at [source] that is verified against the certificate at [certificate]. */
	fun list(
		certificate: String? = null,
		source: String = "https://tl.example.org/list.xml",
		name: String = "institution",
	) = CustomTrustedListConfig(name = name, source = source, signingCertPath = certificate)

	/** The warning that the signing certificate at [path] of the list called [name] cannot be read. */
	fun unreadable(path: String, name: String = "institution") =
		LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_SIGNING_CERTIFICATE_UNREADABLE, name, path)

	/** The warning that names the lists [hosts] as ones that could not be refreshed. */
	fun notRefreshed(count: String, hosts: String) =
		LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE, count, hosts)

	listOf(
		"/srv/omnisign/certs/tl.pem",
		"/srv/omni sign/seznam důvěry/tl.pem",
		"certs/tl.pem",
		"""C:\ProgramData\omnisign\tl.pem""",
		"""\\fileserver\omnisign$\tl.pem""",
		"""\\?\C:\ProgramData\omnisign\tl.pem""",
		"C:/ProgramData/omnisign/tl.pem",
	).forEach { path ->
		test("a warning names the signing certificate at $path by its file name alone") {
			val names = TrustedListFileNames(configWith(list(path)))

			names.shownIn(unreadable(path)) shouldBe unreadable("tl.pem")
			names.shownIn(LocalizableText.Literal(unreadable(path).english())) shouldBe
				LocalizableText.Literal(unreadable("tl.pem").english())
		}
	}

	test("a list read from a file is named without its directory, in a list of several too") {
		val names = TrustedListFileNames(
			configWith(
				list(source = "file:///srv/tl/one.xml", name = "one"),
				list(source = """D:\tl\two.xml""", name = "two"),
			)
		)
		val written = notRefreshed("3 trusted lists", """file:///srv/tl/one.xml, D:\tl\two.xml, tl.example.org""")
		val shown = notRefreshed("3 trusted lists", "one.xml, two.xml, tl.example.org")

		names.shownIn(written) shouldBe shown
		names.shownIn(LocalizableText.Literal(written.english())) shouldBe LocalizableText.Literal(shown.english())
	}

	test("a list without a name is called by its file name alone") {
		val source = "file:///srv/tl/list.xml"
		val names = TrustedListFileNames(configWith(list("/srv/tl/tl.pem", source, name = "")))
		val written = unreadable("/srv/tl/tl.pem", name = source)
		val shown = unreadable("tl.pem", name = "list.xml")

		names.shownIn(written) shouldBe shown
		names.shownIn(LocalizableText.Literal(written.english())) shouldBe LocalizableText.Literal(shown.english())
	}

	test("a path is shortened only where it stands whole, and the longer of two that start alike as a whole") {
		val names = TrustedListFileNames(configWith(list("/srv/tl"), list("/srv/tl copy/tl.pem", name = "copy")))

		names.shownIn(unreadable("/srv/tl copy/tl.pem")) shouldBe unreadable("tl.pem")
		names.shownIn(unreadable("/srv/tl")) shouldBe unreadable("tl")
		listOf("https://tl.example.gov/srv/tl", "/srv/tl.old", "/srv/tl/other.pem").forEach {
			names.shownIn(unreadable(it)) shouldBe unreadable(it)
		}
	}

	test("a dollar sign and a backslash in a file name stay as they are") {
		val path = "/srv/tl/$1\${name}.pem"

		TrustedListFileNames(configWith(list(path))).shownIn(unreadable(path)) shouldBe unreadable("$1\${name}.pem")
	}

	test("a warning that names no file of the configuration stays as it is") {
		val warnings = listOf(
			unreadable("/srv/other/tl.pem"),
			notRefreshed("1 trusted list", "tl.example.org"),
			LocalizableText.of(MessageKey.VALIDATION_TRUST_STORE_UNREADABLE),
			LocalizableText.Literal("The request for https://tl.example.org/list.xml failed / was refused."),
			LocalizableText.Literal(""),
		)
		val configs = listOf(
			configWith(),
			configWith(list()),
			configWith(list("/srv/tl/tl.pem")),
			configWith(list("tl.pem")),
			configWith(list(certificate = "", source = "/")),
		)

		configs.forEach { config ->
			warnings.map(TrustedListFileNames(config)::shownIn) shouldBe warnings
		}
	}

	test("the warnings of a signed document keep what else they hold") {
		val path = "/srv/tl/tl.pem"
		val warnings = listOf(
			AnnotatedWarning(LocalizableText.Literal(unreadable(path).english())),
			AnnotatedWarning(
				LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "1 certificate"),
				affectedIds = listOf("C-1"),
				idNames = mapOf("C-1" to "Alice"),
			),
		)

		warnings.withTrustedListFileNames(configWith(list(path))) shouldBe listOf(
			AnnotatedWarning(LocalizableText.Literal(unreadable("tl.pem").english())),
			warnings[1],
		)
	}
})
