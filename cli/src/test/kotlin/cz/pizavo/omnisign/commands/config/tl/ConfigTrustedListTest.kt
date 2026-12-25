package cz.pizavo.omnisign.commands.config.tl

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.file.isReadableDataFile
import cz.pizavo.omnisign.cli.withRelativeFile
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.usecase.ManageTrustedListsUseCase
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.koin.dsl.module
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteIfExists

/**
 * Behavioral tests for how `config tl add`, `list` and `remove` report a failure, and for the
 * warnings `add` gives about a list it registers and the signing certificate's path it stores.
 *
 * Each failure is explained on stderr with exit status 1, so a script never takes a trusted list it
 * failed to register for one that validation will use. A list registered without a signing
 * certificate is not verified, which `add` says on stderr, and it says too when such a list is
 * fetched over plain HTTP, where anyone on the network path can change it, and which other lists are
 * loaded from the same address; `--quiet` leaves out the confirmations of `add` and `remove`, never
 * those warnings. `list --json` writes the lists as a JSON
 * object and nothing else, a failure included. A signing certificate given by a relative path is
 * stored by its absolute path, which runs in other directories still find.
 *
 * The source is stored in a form DSS reads: a URL with its scheme in lower case, and a `file:` URL
 * or a path as the `file:` URL of the file. A source `add` cannot read, a scheme DSS does not fetch
 * over, a URL without a host or a local file that is not there, is refused before anything is
 * registered, rather than registered as a file name that fails only when the list is next used. A file
 * that cloud storage keeps as a placeholder is taken, and a special file is not.
 * A `file:` URL whose host is a drive letter is refused before any file is looked up, since Windows
 * would look for a computer of that name on the network; these specs check it through the lookup
 * `trustedListSource` takes, never through a real one, as they check that a `file:` URL naming a
 * computer is looked up.
 */
class ConfigTrustedListTest : FunSpec({

	val manageTl: ManageTrustedListsUseCase = mockk()

	extension(
		KoinExtension(
			module { single { manageTl } },
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest {
		clearMocks(manageTl)
		coEvery { manageTl.listTrustedLists(any()) } returns emptyList<CustomTrustedListConfig>().right()
	}

	test("add names a profile that does not exist and exits non-zero") {
		coEvery { manageTl.addTrustedList(any(), "ghost") } returns ConfigurationError.noProfileNamed("ghost").left()

		val result = Omnisign().test(
			listOf(
				"config", "tl", "add",
				"--name", "internal",
				"--source", "https://tl.omnisign.test/tl.xml",
				"--profile", "ghost",
			),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "No profile named 'ghost' found"
	}

	test("list names a profile that does not exist and exits non-zero") {
		coEvery { manageTl.listTrustedLists("ghost") } returns ConfigurationError.noProfileNamed("ghost").left()

		val result = Omnisign().test(listOf("config", "tl", "list", "--profile", "ghost"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "No profile named 'ghost' found"
	}

	test("remove names a trusted list that is not registered and exits non-zero") {
		coEvery { manageTl.removeTrustedList("internal", null) } returns
			ConfigurationError.trustedListNotFound("internal").left()

		val result = Omnisign().test(listOf("config", "tl", "remove", "internal"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "No trusted list named 'internal' found"
	}

	test("add warns that a list fetched over plain HTTP without a signing certificate can be changed on the way") {
		coEvery { manageTl.addTrustedList(any(), null) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "tl", "add", "--name", "internal", "--source", "http://tl.omnisign.test/tl.xml"),
		)

		result.statusCode shouldBe 0
		result.stdout shouldContain "Trusted list 'internal' registered in global config."
		result.stderr shouldContain "TL signature will not be verified"
		result.stderr shouldContain "The TL is fetched over plain HTTP: it arrives unencrypted and nothing checks its " +
			"signature, so anyone on the network path can change the certificates it lists. " +
			"Use an https:// URL or --signing-cert."
	}

	test("add with --quiet leaves out its confirmation and keeps its warnings on stderr") {
		coEvery { manageTl.addTrustedList(any(), null) } returns Unit.right()

		val result = Omnisign().test(
			listOf("--quiet", "config", "tl", "add", "--name", "internal", "--source", "http://tl.omnisign.test/tl.xml"),
		)

		result.statusCode shouldBe 0
		result.stdout shouldBe ""
		result.stderr shouldContain "TL signature will not be verified"
		result.stderr shouldContain "The TL is fetched over plain HTTP"
	}

	test("remove with --quiet leaves out its confirmation") {
		coEvery { manageTl.removeTrustedList("internal", null) } returns Unit.right()

		val quiet = Omnisign().test(listOf("--quiet", "config", "tl", "remove", "internal"))
		val plain = Omnisign().test(listOf("config", "tl", "remove", "internal"))

		quiet.statusCode shouldBe 0
		quiet.stdout shouldBe ""
		plain.stdout shouldContain "Trusted list 'internal' removed from global config."
	}

	test("list writes the registered lists as JSON with --json, and nothing else on stdout") {
		coEvery { manageTl.listTrustedLists("archive") } returns listOf(
			CustomTrustedListConfig("national", "https://tl.omnisign.test/tl.xml", "/certs/tl-signer.pem"),
			CustomTrustedListConfig("internal", "file:///lists/internal.xml"),
		).right()

		val result = Omnisign().test(listOf("--json", "config", "tl", "list", "--profile", "archive"))

		result.statusCode shouldBe 0
		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", true)
			put("profile", "archive")
			putJsonArray("trustedLists") {
				addJsonObject {
					put("name", "national")
					put("source", "https://tl.omnisign.test/tl.xml")
					put("signingCertPath", "/certs/tl-signer.pem")
				}
				addJsonObject {
					put("name", "internal")
					put("source", "file:///lists/internal.xml")
					put("signingCertPath", null as String?)
				}
			}
			put("error", null as String?)
		}
	}

	test("list writes an empty JSON list with --json when no list is registered globally") {
		coEvery { manageTl.listTrustedLists(null) } returns emptyList<CustomTrustedListConfig>().right()

		val result = Omnisign().test(listOf("--json", "config", "tl", "list"))

		result.statusCode shouldBe 0
		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", true)
			put("profile", null as String?)
			putJsonArray("trustedLists") {}
			put("error", null as String?)
		}
	}

	test("list writes a failure as a JSON error with --json and exits non-zero") {
		coEvery { manageTl.listTrustedLists("ghost") } returns ConfigurationError.noProfileNamed("ghost").left()

		val result = Omnisign().test(listOf("--json", "config", "tl", "list", "--profile", "ghost"))

		result.statusCode shouldBe 1
		val json = Json.parseToJsonElement(result.stdout).jsonObject
		json.keys shouldBe setOf("success", "profile", "trustedLists", "error")
		json["success"] shouldBe JsonPrimitive(false)
		json["trustedLists"] shouldBe JsonArray(emptyList())
		json["error"]!!.jsonObject["message"]!!.jsonPrimitive.content shouldContain "No profile named 'ghost' found"
	}

	test("add gives no warning about plain HTTP when a signing certificate verifies the list") {
		coEvery { manageTl.addTrustedList(any(), null) } returns Unit.right()
		val signingCertificate = tempfile(suffix = ".pem")

		val result = Omnisign().test(
			listOf(
				"config", "tl", "add",
				"--name", "internal",
				"--source", "http://tl.omnisign.test/tl.xml",
				"--signing-cert", signingCertificate.path,
			),
		)

		result.statusCode shouldBe 0
		result.stderr shouldNotContain "will not be verified"
		result.stderr shouldNotContain "plain HTTP"
	}

	test("add warns only that the signature will not be verified for an HTTPS list without a signing certificate") {
		coEvery { manageTl.addTrustedList(any(), null) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "tl", "add", "--name", "internal", "--source", "https://tl.omnisign.test/tl.xml"),
		)

		result.statusCode shouldBe 0
		result.stderr shouldContain "TL signature will not be verified"
		result.stderr shouldNotContain "plain HTTP"
	}

	test("add names the other lists of the global config that are loaded from the same address") {
		val source = "https://TL.omnisign.test:443/tl.xml"
		coEvery { manageTl.addTrustedList(any(), null) } returns Unit.right()
		coEvery { manageTl.listTrustedLists(null) } returns listOf(
			CustomTrustedListConfig("national", "https://tl.omnisign.test/tl.xml", "/certs/tl-signer.pem"),
			CustomTrustedListConfig("elsewhere", "https://tl.omnisign.test/other.xml"),
			CustomTrustedListConfig("internal", source),
		).right()

		val result =
			Omnisign().test(listOf("--quiet", "config", "tl", "add", "--name", "internal", "--source", source))

		result.statusCode shouldBe 0
		result.stdout shouldBe ""
		result.stderr shouldContain "Also loaded from this address: 'national'. The certificates on the list stay " +
			"trusted until all of these lists are removed."
	}

	test("add to a profile names the lists of the profile and the global ones it takes over") {
		val source = "https://tl.omnisign.test/tl.xml"
		coEvery { manageTl.addTrustedList(any(), "archive") } returns Unit.right()
		coEvery { manageTl.listTrustedLists("archive") } returns listOf(
			CustomTrustedListConfig("national", source),
			CustomTrustedListConfig("partners", "https://tl.omnisign.test/partners.xml"),
			CustomTrustedListConfig("internal", source),
		).right()
		coEvery { manageTl.listTrustedLists(null) } returns
			listOf("internal", "partners", "state").map { CustomTrustedListConfig(it, source) }.right()

		val result = Omnisign().test(
			listOf("config", "tl", "add", "--name", "internal", "--source", source, "--profile", "archive"),
		)

		result.statusCode shouldBe 0
		result.stderr shouldContain "Also loaded from this address: 'national', 'state' (global config). The"
	}

	test("add says nothing of the address when no other list is loaded from it") {
		coEvery { manageTl.addTrustedList(any(), null) } returns Unit.right()
		coEvery { manageTl.listTrustedLists(null) } returns
			listOf(CustomTrustedListConfig("internal", "https://tl.omnisign.test/tl.xml")).right()

		val result = Omnisign().test(
			listOf("config", "tl", "add", "--name", "internal", "--source", "https://tl.omnisign.test/tl.xml"),
		)

		result.statusCode shouldBe 0
		result.stderr shouldNotContain "this address"
	}

	test("add stores a signing certificate given by a relative path as its absolute path") {
		val registered = slot<CustomTrustedListConfig>()
		coEvery { manageTl.addTrustedList(capture(registered), null) } returns Unit.right()

		withRelativeFile("signer.pem") { typed, stored ->
			val result = Omnisign().test(
				listOf(
					"config", "tl", "add",
					"--name", "internal",
					"--source", "https://tl.omnisign.test/tl.xml",
					"--signing-cert", typed,
				),
			)

			result.statusCode shouldBe 0
			registered.captured.signingCertPath shouldBe stored
		}
	}

	/** Run `config tl add` with [source] and return the source it registered. */
	fun registeredSource(source: String): String {
		val registered = slot<CustomTrustedListConfig>()
		coEvery { manageTl.addTrustedList(capture(registered), null) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "tl", "add", "--name", "internal", "--source", source))

		result.statusCode shouldBe 0
		return registered.captured.source
	}

	/** Run `config tl add` with [source], check that it is refused and nothing is registered, and return stderr. */
	fun refusal(source: String): String {
		val result = Omnisign().test(listOf("config", "tl", "add", "--name", "internal", "--source", source))

		result.statusCode shouldBe 1
		coVerify(exactly = 0) { manageTl.addTrustedList(any(), any()) }
		return result.stderr
	}

	test("add stores a URL whose scheme is written in upper case with the scheme in lower case") {
		registeredSource(" HTTPS://tl.omnisign.test/Lists/TL.xml ") shouldBe "https://tl.omnisign.test/Lists/TL.xml"
	}

	test("add warns about plain HTTP whatever case its scheme is written in") {
		coEvery { manageTl.addTrustedList(any(), null) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "tl", "add", "--name", "internal", "--source", "HTTP://tl.omnisign.test/tl.xml"),
		)

		result.statusCode shouldBe 0
		result.stderr shouldContain "fetched over plain HTTP"
	}

	test("add stores a file: URL, with one slash or three and in any case, as the file: URL of the file") {
		val file = tempfile(suffix = ".xml")
		val expected = file.toPath().toUri().toString()

		registeredSource(file.toURI().toString()) shouldBe expected
		registeredSource(expected) shouldBe expected
		registeredSource("FILE:" + file.toURI().toString().removePrefix("file:")) shouldBe expected
	}

	test("add stores a file given by a relative path as the file: URL of its absolute path") {
		withRelativeFile("tl.xml") { typed, stored ->
			registeredSource(typed) shouldBe Path(stored).toUri().toString()
		}
	}

	test("add refuses a scheme a trusted list cannot be fetched over, such as a mistyped one") {
		refusal("htps://tl.omnisign.test/tl.xml") shouldContain
			"'htps' is not a scheme a trusted list can be fetched over"
	}

	test("add refuses a path or a file: URL where no readable file is") {
		val folder = tempdir()
		val absent = folder.resolve("absent.xml")

		refusal(absent.path) shouldContain "No readable file is at ${absent.toPath()}"
		refusal(absent.toURI().toString()) shouldContain "No readable file is at ${absent.toPath()}"
		refusal(folder.path) shouldContain "No readable file is at ${folder.toPath()}"
	}

	/**
	 * Run [block] on the file of a Unix domain socket, which holds no data, and which Java counts as no regular file on
	 * any system, as it counts a placeholder of cloud storage on Windows.
	 */
	fun withSocketFile(block: (Path) -> Unit) {
		val folder = createTempDirectory("os").toRealPath()
		val file = folder.resolve("tl.xml")
		try {
			ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
				server.bind(UnixDomainSocketAddress.of(file))
				block(file)
			}
		} finally {
			file.deleteIfExists()
			folder.deleteIfExists()
		}
	}

	/** Run [block] on a file that Java counts as no regular file but [isReadableDataFile] takes, as a placeholder is. */
	fun withPlaceholder(block: (Path) -> Unit) = withSocketFile { file ->
		mockkStatic(Path::isReadableDataFile)
		every { file.isReadableDataFile(any()) } returns true
		try {
			block(file)
		} finally {
			unmockkStatic(Path::isReadableDataFile)
		}
	}

	test("add takes a file that cloud storage keeps as a placeholder, by its path and by its file: URL") {
		withPlaceholder { file ->
			val expected = file.toUri().toString()

			registeredSource(file.toString()) shouldBe expected
			registeredSource(expected) shouldBe expected
		}
	}

	test("add refuses a special file") {
		withSocketFile { socket -> refusal(socket.toString()) shouldContain "No readable file is at $socket" }
	}

	test("add refuses a URL that names no host") {
		refusal("https:/tl.xml") shouldContain "'https:/tl.xml' names no host"
		refusal("https:///tl.xml") shouldContain "'https:///tl.xml' names no host"
	}

	test("add refuses a URL or a file: URL that does not parse as one") {
		refusal("https://tl.omnisign.test/a b.xml") shouldContain "is not a valid URL"
		refusal("file:///nowhere/a b.xml") shouldContain "is not a valid file: URL"
		refusal("file:/nowhere/tl.xml?version=2") shouldContain "is not a valid file: URL or file path"
	}

	test("add refuses a file: URL whose host is a drive letter before it looks for any file") {
		val noLookup: (Path) -> Boolean = { error("looked up $it") }

		trustedListSource("file://C:/lists/tl.xml", noLookup).shouldBeLeft() shouldBe
			"'file://C:/lists/tl.xml' names C as a computer on the network, not the drive C:; " +
			"write file:///C:/lists/tl.xml for the file on that drive"
		trustedListSource("FILE://d/lists/tl.xml", noLookup).shouldBeLeft() shouldContain
			"write file:///d:/lists/tl.xml for the file on that drive"
	}

	test("add looks for the file a file: URL names on a computer of the network, as Windows reads it")
		.config(enabledIf = { File.separatorChar == '\\' }) {
			shouldThrow<IllegalStateException> {
				trustedListSource("file://server/share/tl.xml") { error("looked up $it") }
			}.message shouldBe "looked up \\\\server\\share\\tl.xml"
		}
})
