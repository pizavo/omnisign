package cz.pizavo.omnisign.commands.config.tl

import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.path
import cz.pizavo.omnisign.cli.OutputConfig
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.toStoredPath
import cz.pizavo.omnisign.data.file.isReadableDataFile
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.sharingAddressOf
import cz.pizavo.omnisign.domain.usecase.ManageTrustedListsUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.toPath

/** A URL scheme at the start of a source, two characters or more, so that a drive letter is none. */
private val URL_SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]+):")

/** The schemes other than `file` that DSS downloads a trusted list over. */
private val DOWNLOAD_SCHEMES = setOf("https", "http", "ftp", "ldap")

/** The authority of a `file:` URL that names a drive, such as the `C:` of `file://C:/tl.xml`, not a host. */
private val DRIVE_LETTER_AUTHORITY = Regex("[A-Za-z]:?")

/**
 * CLI subcommand for registering a custom trusted list source.
 *
 * The source may be a URL DSS downloads a trusted list over, HTTPS above all, a `file:` URL or the
 * path of a locally compiled TL XML; [trustedListSource] reads it, and the command refuses one it
 * cannot read before it registers anything.  An optional PEM/DER certificate can be supplied that
 * the TL's own XML signature must verify against; a TL that does not verify supplies no trust.  Its
 * path is stored absolute ([toStoredPath]), as a local [source] is, so that the list is verified
 * whatever directory OmniSign later runs in.  Without one, the command warns on stderr that the
 * signature will not be verified, and also that a plain `http://` source arrives unencrypted, so that
 * anyone on the network path can change it.  It warns too of every other list that is loaded from the
 * same address ([othersAtAddressOf]), because removing one of them alone would change nothing.
 * `--quiet` leaves out the confirmation, not the warnings.
 * When [profile] is specified the entry is stored inside that profile's validation config; otherwise
 * it is stored in the global config.
 */
class TrustedListAdder : CliktCommand(name = "add"), KoinComponent {
	private val manageTl: ManageTrustedListsUseCase by inject()
	private val output by requireObject<OutputConfig>()

	private val name by option(
		"--name", "-n",
		help = "Unique label for this trusted list (used in profiles and `tl remove`)"
	).required()

	private val source by option(
		"--source", "-s",
		help = "Source of the TL XML: an https:// URL (e.g. https://example.com/tl.xml), an http://, ftp:// " +
				"or ldap:// URL, a file: URL, or the path of an existing file (e.g. /path/to/tl.xml)"
	).convert { trustedListSource(it).getOrElse { reason -> fail(reason) } }.required()

	private val signingCert by option(
		"--signing-cert",
		help = "Path to the PEM or DER certificate the TL's XML signature must verify against; " +
				"a TL that does not verify is not used (strongly recommended for non-EU trusted lists)"
	).path(mustExist = true, canBeDir = false, mustBeReadable = true)

	private val profile by option(
		"--profile", "-p",
		help = "Store this trusted list in the given profile's validation config instead of the global config"
	)

	override fun help(context: Context): String =
		"Register a custom trusted list source (URL or local file)"

	override fun run(): Unit = runBlocking {
		val tl = CustomTrustedListConfig(
			name = name,
			source = source,
			signingCertPath = signingCert?.toStoredPath()
		)
		manageTl.addTrustedList(tl, profile).fold(
			ifLeft = { failWith(it) },
			ifRight = {
				val scope = profile?.let { "profile '$it'" } ?: "global config"
				if (!output.quiet) echo("✅ Trusted list '$name' registered in $scope.")
				if (tl.signingCertPath == null) {
					echo("⚠️  No signing certificate provided — TL signature will not be verified.", err = true)
					if (source.startsWith("http://")) {
						echo(
							"⚠️  The TL is fetched over plain HTTP: it arrives unencrypted and nothing checks its " +
									"signature, so anyone on the network path can change the certificates it lists. " +
									"Use an https:// URL or --signing-cert.",
							err = true,
						)
					}
				}
				val others = othersAtAddressOf(tl)
				if (others.isNotEmpty()) {
					echo(
						"⚠️  Also loaded from this address: ${others.joinToString()}. The certificates on the list " +
								"stay trusted until all of these lists are removed.",
						err = true,
					)
				}
			}
		)
	}

	/**
	 * The names of the lists that are loaded from the same address as [tl] and used beside it: those registered
	 * where it is, and for a list of a [profile] the global ones it takes over. None when they cannot be read.
	 */
	private suspend fun othersAtAddressOf(tl: CustomTrustedListConfig): List<String> {
		val beside = manageTl.listTrustedLists(profile).getOrElse { emptyList() }
		val global = if (profile == null) emptyList() else manageTl.listTrustedLists().getOrElse { emptyList() }
		return beside.sharingAddressOf(tl).map { "'${it.name}'" } +
				global.sharingAddressOf(tl, replacing = beside).map { "'${it.name}' (global config)" }
	}
}

/**
 * The source to store for the trusted list [typed] names, or why it names none.
 *
 * A source without a URL scheme is a file path and a `file:` URL names a file, in any slash form;
 * both are stored as the `file:` URL of that file once [isReadableFile] finds it ([localFileUri]).
 * A `file:` URL whose host is a drive letter is refused before that ([driveLetterHostRefusal]). A
 * URL over one of [DOWNLOAD_SCHEMES] is stored as typed but for its scheme ([downloadUrl]). Any other
 * scheme, such as a mistyped `htps`, is refused rather than read as part of a file name.
 */
internal fun trustedListSource(
	typed: String,
	isReadableFile: (Path) -> Boolean = { it.isReadableDataFile() },
): Either<String, String> {
	val source = typed.trim()
	val scheme = URL_SCHEME.find(source)?.groupValues?.get(1)?.lowercase()
		?: return localFileUri(source, isReadableFile) { Path(source) }
	val url = scheme + source.substring(scheme.length)
	return when (scheme) {
		"file" -> driveLetterHostRefusal(source, url)?.left()
			?: localFileUri(source, isReadableFile) { URI(url).toPath() }
		in DOWNLOAD_SCHEMES -> downloadUrl(source, url)
		else -> ("'$scheme' is not a scheme a trusted list can be fetched over; " +
				"use https, http, ftp, ldap or file, or give a file path").left()
	}
}

/**
 * Why the `file:` URL [url], typed as [typed], is refused for naming a drive as its host, as
 * `file://C:/tl.xml` does, or `null` when it does not. Windows would read such a URL as the share of
 * a computer named `C` and look for that computer on the network, so it is refused before any file
 * is looked up, with the URL that names the drive instead.
 */
private fun driveLetterHostRefusal(typed: String, url: String): String? {
	val uri = try {
		URI(url)
	} catch (_: URISyntaxException) {
		return null
	}
	val authority = uri.rawAuthority ?: return null
	if (!DRIVE_LETTER_AUTHORITY.matches(authority)) return null
	val drive = authority.first()
	return "'$typed' names $drive as a computer on the network, not the drive $drive:; " +
			"write file:///$drive:${uri.rawPath} for the file on that drive"
}

/**
 * The `file:` URL of the absolute, normalized path [path] gives for the source [typed], or why that
 * names no file: [path] throws on a malformed URL or path, or [isReadableFile] finds no readable
 * file there.
 */
private fun localFileUri(typed: String, isReadableFile: (Path) -> Boolean, path: () -> Path): Either<String, String> {
	val file = try {
		path().toAbsolutePath().normalize()
	} catch (_: URISyntaxException) {
		return "'$typed' is not a valid file: URL".left()
	} catch (_: IllegalArgumentException) {
		return "'$typed' is not a valid file: URL or file path".left()
	}
	if (!isReadableFile(file)) return "No readable file is at $file".left()
	return file.toUri().toString().right()
}

/**
 * The URL [url], the source [typed] with its scheme in lower case, which DSS matches only so, or why
 * it is none DSS can download: it does not parse as a URL, or it names no host.
 */
private fun downloadUrl(typed: String, url: String): Either<String, String> {
	val uri = try {
		URI(url)
	} catch (_: URISyntaxException) {
		return "'$typed' is not a valid URL".left()
	}
	if (uri.host == null) return "'$typed' names no host to download the trusted list from".left()
	return url.right()
}
