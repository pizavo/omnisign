package cz.pizavo.omnisign.ui.platform

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlin.io.path.createFile
import kotlin.io.path.div

/**
 * Verifies what the desktop stores for a custom trusted list's source as typed: a URL DSS can fetch
 * as written, an absolute file path as its `file:` URI, and nothing for a source DSS could not load;
 * and which signing certificate paths it accepts.
 */
class TrustedListSourceTest : FunSpec({

	test("a URL over a scheme DSS fetches is kept as written") {
		listOf(
			"https://tl.example.org/tl.xml",
			"http://tl.example.org/tl.xml",
			"ftp://tl.example.org/tl.xml",
			"ldap://ldap.example.org/cn=tl",
			"file:///srv/tl/corp.xml",
			"file:/srv/tl/corp.xml",
			"file://fileserver/tl/corp.xml",
		).forEach { trustedListSourceUri(it) shouldBe it }
	}

	test("a scheme in capitals is stored in lower case, as DSS matches it, and the rest as written") {
		trustedListSourceUri("HTTPS://tl.example.org/TL.xml") shouldBe "https://tl.example.org/TL.xml"
		trustedListSourceUri("File:///srv/TL/corp.xml") shouldBe "file:///srv/TL/corp.xml"
	}

	test("an absolute file path is kept as its file URI") {
		val path = tempdir().toPath() / "corp tl.xml"

		trustedListSourceUri(path.toString()) shouldBe path.toUri().toString()
	}

	test("a source DSS could not load is refused") {
		listOf(
			"tl/corp.xml",
			"corp.xml",
			"file:///C:\\tls\\corp.xml",
			"file:corp.xml",
			"https:///tl.xml",
			"https://tl.example.org/a b.xml",
			"mailto:tl@example.org",
			"gopher://tl.example.org/tl.xml",
			"/srv/tl${Char(0)}.xml",
		).forEach { trustedListSourceUri(it).shouldBeNull() }
	}

	test("a signing certificate is accepted only as a readable file named by its absolute path") {
		val directory = tempdir().toPath()
		val certificate = (directory / "signer.pem").createFile()

		isReadableCertificateFile(certificate.toString()).shouldBeTrue()
		isReadableCertificateFile((directory / "missing.pem").toString()).shouldBeFalse()
		isReadableCertificateFile(directory.toString()).shouldBeFalse()
		isReadableCertificateFile("signer.pem").shouldBeFalse()
		isReadableCertificateFile("$certificate${Char(0)}").shouldBeFalse()
	}
})
