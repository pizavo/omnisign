package cz.pizavo.omnisign.api.model.responses

import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateRef
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/**
 * Verifies that the configuration the server answers with names its files without the directories
 * that hold them, see [withServerFileNames].
 */
class ServerFileNamesTest : FunSpec({

	/** The source a client sees of a trusted list the server reads from [source]. */
	fun shownSource(source: String): String =
		ValidationConfig(customTrustedLists = listOf(CustomTrustedListConfig("list", source)))
			.withServerFileNames().customTrustedLists.single().source

	/** The path a client sees of the validation policy the server keeps at [path]. */
	fun shownPolicy(path: String?): String? =
		ValidationConfig(customPolicyPath = path).withServerFileNames().customPolicyPath

	val onServer = ValidationConfig(
		policyType = ValidationPolicyType.CUSTOM_FILE,
		customPolicyPath = "/srv/omnisign/policy.xml",
		customTrustedLists = listOf(
			CustomTrustedListConfig("local", "file:///srv/omnisign/local-list.xml", "/srv/omnisign/signer.pem"),
			CustomTrustedListConfig("web", "https://tl.example.org/lists/web-list.xml"),
		),
		trustedCertificates = listOf(
			TrustedCertificateRef(path = "certs/ca.der", type = TrustedCertificateType.CA, fingerprint = "sha256-00"),
			TrustedCertificateRef(inline = "TUlJ/w==", type = TrustedCertificateType.TSA),
		),
	)
	val shown = ValidationConfig(
		policyType = ValidationPolicyType.CUSTOM_FILE,
		customPolicyPath = "policy.xml",
		customTrustedLists = listOf(
			CustomTrustedListConfig("local", "local-list.xml", "signer.pem"),
			CustomTrustedListConfig("web", "https://tl.example.org/lists/web-list.xml"),
		),
		trustedCertificates = listOf(
			TrustedCertificateRef(path = "ca.der", type = TrustedCertificateType.CA, fingerprint = "sha256-00"),
			TrustedCertificateRef(inline = "TUlJ/w==", type = TrustedCertificateType.TSA),
		),
	)

	test("the global settings, a profile and the resolved configuration name files without directories") {
		val global = GlobalConfig(validation = onServer)

		global.toResponse().validation shouldBe shown
		ProfileConfig(name = "archival", validation = onServer).toResponse().validation shouldBe shown
		val resolved = ResolvedConfig.resolve(global, null, null).shouldBeRight().toResponse(null).validation
		resolved.customPolicyPath shouldBe shown.customPolicyPath
		resolved.customTrustedLists shouldBe shown.customTrustedLists
	}

	test("a profile without validation settings of its own stays without them") {
		ProfileConfig(name = "plain").toResponse().validation.shouldBeNull()
	}

	test("a path is named by its last part, whichever separators it uses") {
		shownPolicy("/etc/omnisign/policy.xml") shouldBe "policy.xml"
		shownPolicy("C:\\OmniSign\\policy.xml") shouldBe "policy.xml"
		shownPolicy("C:/OmniSign/policies\\policy.xml") shouldBe "policy.xml"
		shownPolicy("\\\\files\\omnisign\\policy.xml") shouldBe "policy.xml"
		shownPolicy("/etc/omnisign/policies/") shouldBe "policies"
		shownPolicy("policy.xml") shouldBe "policy.xml"
		shownPolicy(null).shouldBeNull()
	}

	test("a trusted list read from a file is named by it, however the file is written") {
		listOf(
			"file:///srv/omnisign/list.xml",
			"file:/srv/omnisign/list.xml",
			"FILE:///srv/omnisign/list.xml",
			"file:///C:/OmniSign/list.xml",
			"/srv/omnisign/list.xml",
			"C:\\OmniSign\\list.xml",
			"C://OmniSign/list.xml",
		).forEach { shownSource(it) shouldBe "list.xml" }
	}

	test("a trusted list that is downloaded keeps its URL") {
		listOf(
			"https://tl.example.org/lists/list.xml",
			"HTTP://tl.example.org/lists/list.xml?country=CZ",
			"ftp://tl.example.org/lists/list.xml",
			"ldap://tl.example.org/cn=list,o=example",
		).forEach { shownSource(it) shouldBe it }
	}
})
