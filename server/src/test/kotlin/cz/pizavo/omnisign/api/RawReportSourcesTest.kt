package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlin.time.Instant

/**
 * Verifies that [withShownTrustedListSources] leaves the credentials of a configured trusted list's
 * URL out of every raw report, as JAXB wrote the URL there, and changes nothing else.
 */
class RawReportSourcesTest : FunSpec({

	/** The configuration that trusts the lists at [sources]. */
	fun configWith(vararg sources: String): ResolvedConfig = ResolvedConfig.resolve(
		GlobalConfig(
			validation = ValidationConfig(
				customTrustedLists = sources.map { CustomTrustedListConfig(name = "list at $it", source = it) },
			),
		),
		null,
		null,
	).getOrNull().shouldNotBeNull()

	/** A report that holds [rawReports]. */
	fun reportOf(vararg rawReports: Pair<RawReportFormat, String>) = ValidationReport(
		documentName = "contract.pdf",
		validationTime = Instant.parse("2026-01-01T00:00:00Z"),
		overallResult = ValidationResult.NO_SIGNATURES,
		signatures = emptyList(),
		rawReports = mapOf(*rawReports),
	)

	/** What becomes of the raw report [xml] under the configuration that trusts the lists at [sources]. */
	fun shown(xml: String, vararg sources: String): String =
		reportOf(RawReportFormat.XML_DIAGNOSTIC to xml).withShownTrustedListSources(configWith(*sources))
			.rawReports.getValue(RawReportFormat.XML_DIAGNOSTIC)

	test("each raw report names a list whose URL holds credentials without them") {
		val url = "https://user:secret@tl.example.org/list.xml"
		val shownUrl = "https://...@tl.example.org/list.xml"

		reportOf(
			RawReportFormat.XML_DIAGNOSTIC to "<Url>$url</Url><Url>$url</Url>",
			RawReportFormat.XML_DETAILED to "<AdditionalInfo>Trusted List : $url</AdditionalInfo>",
		).withShownTrustedListSources(configWith(url)) shouldBe reportOf(
			RawReportFormat.XML_DIAGNOSTIC to "<Url>$shownUrl</Url><Url>$shownUrl</Url>",
			RawReportFormat.XML_DETAILED to "<AdditionalInfo>Trusted List : $shownUrl</AdditionalInfo>",
		)
	}

	test("a URL is found as JAXB escapes it, in an element and in an attribute") {
		val url = "https://tl.example.org/a&b\"c<d>.xml?user=me&token=secret"

		shown("<Url>https://tl.example.org/a&amp;b\"c&lt;d&gt;.xml?user=me&amp;token=secret</Url>", url) shouldBe
			"<Url>https://tl.example.org/a&amp;b\"c&lt;d&gt;.xml?...</Url>"
		shown("<TL url=\"https://tl.example.org/a&amp;b&quot;c&lt;d&gt;.xml?user=me&amp;token=secret\"/>", url) shouldBe
			"<TL url=\"https://tl.example.org/a&amp;b&quot;c&lt;d&gt;.xml?...\"/>"
	}

	test("a URL that ends in a line break is found as JAXB writes the line break") {
		val url = "https://tl.example.org/list.xml?token=secret"
		val shownUrl = "https://tl.example.org/list.xml?..."

		shown("<Url>$url\n</Url><TL URL=\"$url&#10;\"/>", "$url\n") shouldBe "<Url>$shownUrl</Url><TL URL=\"$shownUrl\"/>"
		shown("<Url>$url&#13;\n</Url><TL URL=\"$url&#13;&#10;\"/>", "$url\r\n") shouldBe
			"<Url>$shownUrl</Url><TL URL=\"$shownUrl\"/>"
	}

	test("a dollar sign and a backslash in a URL stay as they are") {
		val url = "https://user:secret@tl.example.org/$1/\${name}/\\2.xml"

		shown("<Url>$url</Url><TL URL=\"$url\"/>", url) shouldBe
			"<Url>https://...@tl.example.org/$1/\${name}/\\2.xml</Url><TL URL=\"https://...@tl.example.org/$1/\${name}/\\2.xml\"/>"
	}

	test("a URL that another one starts with leaves nothing of the longer one behind") {
		val short = "https://tl.example.org/list.xml?token=secret"
		val long = "${short}er"

		shown("<Url>$short</Url><Url>$long</Url>", short, long) shouldBe
			"<Url>https://tl.example.org/list.xml?...</Url><Url>https://tl.example.org/list.xml?...</Url>"
	}

	test("a URL is replaced only where it stands whole, not where a longer one starts with it") {
		val url = "https://tl.example.org/list.xml?v=1"
		val shownUrl = "https://tl.example.org/list.xml?..."

		shown(
			"<Url>$url</Url><Url>${url}2</Url><TL URL=\"$url\"/><TL URL=\"${url}2\"/>" +
				"<AdditionalInfo>Trusted List : $url</AdditionalInfo>" +
				"<AdditionalInfo>Trusted List : ${url}2</AdditionalInfo>",
			url,
		) shouldBe
			"<Url>$shownUrl</Url><Url>${url}2</Url><TL URL=\"$shownUrl\"/><TL URL=\"${url}2\"/>" +
			"<AdditionalInfo>Trusted List : $shownUrl</AdditionalInfo>" +
			"<AdditionalInfo>Trusted List : ${url}2</AdditionalInfo>"
	}

	test("the path of a file is replaced only where it stands whole, not where another address ends with it") {
		val path = "/lists/tl.xml"
		val url = "https://tl.example.gov$path"

		shown(
			"<Url>$path</Url><Url>$url</Url><TL URL=\"$path\"/><TL URL=\"$url\"/>" +
				"<AdditionalInfo>Důvěryhodný seznam : $path</AdditionalInfo>" +
				"<AdditionalInfo>Důvěryhodný seznam : $url</AdditionalInfo>",
			path,
		) shouldBe
			"<Url>tl.xml</Url><Url>$url</Url><TL URL=\"tl.xml\"/><TL URL=\"$url\"/>" +
			"<AdditionalInfo>Důvěryhodný seznam : tl.xml</AdditionalInfo>" +
			"<AdditionalInfo>Důvěryhodný seznam : $url</AdditionalInfo>"
	}

	test("a source that is part of the markup leaves the report well formed") {
		val xml = "<Report><List Id=\"T-1\"><Url>https://tl.example.org/list.xml</Url><Type/></List></Report>"

		listOf("/", ">", "\"", "Url", "List", " : ").forEach { shown(xml, it) shouldBe xml }
	}

	test("a list read from a file is named without its directory") {
		val source = "file:///srv/omnisign/list.xml"

		shown("<Url>$source</Url>", source) shouldBe "<Url>list.xml</Url>"
	}

	test("a list whose URL holds no credentials, and one the configuration does not name, stay as they are") {
		val xml = "<Url>https://tl.example.org/list.xml</Url><Url>https://ec.europa.eu/tools/lotl.xml?a=b</Url>"

		shown(xml, "https://tl.example.org/list.xml") shouldBe xml
		shown(xml) shouldBe xml
	}
})
