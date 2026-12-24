package cz.pizavo.omnisign.di

import cz.pizavo.omnisign.data.service.Pkcs11CryptoTokenKitResolver
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsService
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import java.io.File
import java.nio.file.Path
import kotlin.time.Duration
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.core.annotation.KoinExperimentalAPI
import org.koin.test.verify.Verification
import org.koin.test.verify.definition
import org.koin.test.verify.injectedParameters

/**
 * Verifies the DI graph shared by every JVM entry point — the CLI, the desktop app, and the server
 * all start from `appModule + jvmRepositoryModule` — declares a home for every dependency it asks
 * for.
 *
 * Koin resolves lazily, so a missing or mistyped binding stays invisible until the first component
 * that needs it is requested: a `NoDefinitionFoundException` at application start, or later still on
 * the first use of a command that happens to reach it. Reflecting over the graph turns that into a
 * compile-adjacent failure here instead.
 *
 * [PasswordCallback] is declared as an extra type rather than a definition because it is the
 * documented platform boundary each entry point fills in itself (terminal prompt, Compose dialog, or
 * the server's non-interactive null), and `MutableStateFlow` because the PKCS#11 warm-up signal is
 * resolved with `getOrNull` and bound by an entry point only where it runs the warm-up. [Boolean] joins the
 * primitives Koin already whitelists (`String`, `Int`, `Long`, `Double`) because `AiaFetchPolicy`
 * takes its switch as a literal that each entry point sets, not as a value from the graph. So does [Duration]
 * for `RevocationDownloadLimits` and `DocumentWorkLimits`.
 * `Pkcs11DiagnosticsService` is given `ProcessBuilder::start` as a literal too, a function with no
 * default, so its definition alone is declared to take a `Function1` rather than every definition.
 *
 * The [Verification] objects are merged before verifying rather than run through Koin's `verifyAll`,
 * which is a plain `forEach { module.verify() }` and so checks each module against its own
 * definitions alone. Under it, every use case in [appModule] would be reported as missing the
 * repository that [jvmRepositoryModule] binds — a false failure whose obvious "fix", widening
 * `extraTypes` until it passes, would suppress the real defects this spec exists to catch.
 */
@OptIn(KoinExperimentalAPI::class)
class JvmKoinGraphTest : FunSpec({

	val extraTypes = listOf(
		PasswordCallback::class,
		MutableStateFlow::class,
		File::class,
		Path::class,
		List::class,
		Boolean::class,
		Duration::class,
	)

	val injections = injectedParameters(
		definition<Pkcs11DiagnosticsService>(Function1::class),
		definition<Pkcs11CryptoTokenKitResolver>(Function1::class),
	)

	test("the shared JVM graph resolves every dependency it declares") {
		val graph = Verification(appModule, extraTypes) + Verification(jvmRepositoryModule, extraTypes, injections)

		graph.verify()
	}
})
