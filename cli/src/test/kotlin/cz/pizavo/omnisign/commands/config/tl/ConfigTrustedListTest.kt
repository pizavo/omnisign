package cz.pizavo.omnisign.commands.config.tl

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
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
import io.mockk.mockk
import io.mockk.slot
import org.koin.dsl.module
import java.io.File
import java.nio.file.Path
import kotlin.io.path.Path

/**
 * Behavioral tests for how `config tl add`, `list` and `remove` report a failure, and for the
 * warnings `add` gives about a list it registers and the signing certificate's path it stores.
 *
 * Each failure is explained on stderr with exit status 1, so a script never takes a trusted list it
 * failed to register for one that validation will use. A list registered without a signing
 * certificate is not verified, which `add` says, and it says too when such a list is fetched over
 * plain HTTP, where anyone on the network path can change it. A signing certificate given by a
 * relative path is stored by its absolute path, which runs in other directories still find.
 *
 * The source is stored in a form DSS reads: a URL with its scheme in lower case, and a `file:` URL
 * or a path as the `file:` URL of the file. A source `add` cannot read, a scheme DSS does not fetch
 * over, a URL without a host or a local file that is not there, is refused before anything is
 * registered, rather than registered as a file name that fails only when the list is next used.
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

	beforeTest { clearMocks(manageTl) }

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
		result.stdout shouldContain "TL signature will not be verified"
		result.stdout shouldContain "The TL is fetched over plain HTTP: it arrives unencrypted and nothing checks its " +
			"signature, so anyone on the network path can change the certificates it lists. " +
			"Use an https:// URL or --signing-cert."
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
		result.stdout shouldNotContain "will not be verified"
		result.stdout shouldNotContain "plain HTTP"
	}

	test("add warns only that the signature will not be verified for an HTTPS list without a signing certificate") {
		coEvery { manageTl.addTrustedList(any(), null) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "tl", "add", "--name", "internal", "--source", "https://tl.omnisign.test/tl.xml"),
		)

		result.statusCode shouldBe 0
		result.stdout shouldContain "TL signature will not be verified"
		result.stdout shouldNotContain "plain HTTP"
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
		result.stdout shouldContain "fetched over plain HTTP"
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
