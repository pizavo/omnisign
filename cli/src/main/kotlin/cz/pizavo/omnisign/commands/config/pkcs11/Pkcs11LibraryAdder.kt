package cz.pizavo.omnisign.commands.config.pkcs11

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.path
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.toStoredPath
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.usecase.ManagePkcs11LibrariesUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI subcommand for registering a custom PKCS#11 middleware library.
 *
 * The registered library is merged into token discovery on every run, on top of the
 * OS-native autodiscovery results.  Use this when a vendor's middleware is installed
 * in a non-standard location or is not registered in the OS smart-card database.  The
 * library's path is stored absolute ([toStoredPath]), so that every later run finds the
 * same file whatever directory it starts in.
 */
class Pkcs11LibraryAdder : CliktCommand(name = "add"), KoinComponent {
    private val managePkcs11: ManagePkcs11LibrariesUseCase by inject()

    private val name by option(
        "--name", "-n",
        help = "Unique label for this library (used in `pkcs11 remove`)"
    ).required()

    private val path by option(
        "--path", "-p",
        help = "Path to the PKCS#11 shared library (.dll / .so / .dylib), stored as an absolute path"
    ).path(mustExist = true, canBeDir = false, mustBeReadable = true).required()

    private val protectedPinPad by option(
        "--protected-pin-pad",
        help = "The middleware collects the PIN on its own secure pad / virtual keyboard; " +
            "OmniSign asks for the PIN itself only when a token has no such pad"
    ).flag()

    override fun help(context: Context): String =
        "Register a custom PKCS#11 middleware library path"

    override fun run(): Unit = runBlocking {
        val library = CustomPkcs11Library(
            name = name,
            path = path.toStoredPath(),
            protectedAuthenticationPath = protectedPinPad,
        )
        managePkcs11.addLibrary(library).fold(
            ifLeft = { failWith(it) },
            ifRight = {
                echo("✅ PKCS#11 library '$name' registered.")
                echo("   Path: ${library.path}")
                if (protectedPinPad) echo("   PIN entry: delegated to the module's own secure pad")
            }
        )
    }
}

