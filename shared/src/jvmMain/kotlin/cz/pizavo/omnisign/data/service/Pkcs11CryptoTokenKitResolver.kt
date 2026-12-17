package cz.pizavo.omnisign.data.service

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * macOS resolver: offers Apple's CryptoTokenKit bridge, `/usr/lib/ssh-keychain.dylib`, as a PKCS#11 library
 * while a smart card or a CryptoTokenKit token extension is present.
 *
 * macOS ships the bridge for OpenSSH. It presents the RSA keys of the cards and tokens CryptoTokenKit reads,
 * a PIV card through the system's own support among them, so such a card can sign without OpenSC; keys of
 * other types stay out of its reach. This is the macOS counterpart to [Pkcs11PcscCalaisResolver] and
 * [Pkcs11LibP11KitModuleResolver], handing [Pkcs11CandidateCollector] what to probe.
 *
 * The bridge is offered only when it is a regular file, since SunPKCS11 loads no other, and only when
 * `security list-smartcards` lists a card or, failing that, `pluginkit -mAT com.apple.ctk.token` lists a token
 * extension. Each command runs for at most [timeoutSeconds]; one that takes longer is killed, logged and
 * counted as finding nothing, so that a hung system service cannot hold up discovery.
 *
 * @property startProcess Starts the process of a command: `ProcessBuilder::start` in the application, a fake
 *   in the specs. It has no default, so that no spec can start a real command by leaving it out.
 * @property timeoutSeconds How long each command may run before it is killed.
 * @property bridgePath Where the bridge library lies.
 */
class Pkcs11CryptoTokenKitResolver(
	private val startProcess: (ProcessBuilder) -> Process,
	private val timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
	private val bridgePath: String = SSH_KEYCHAIN_PATH,
) {

	/**
	 * Name the bridge with the reason it is offered, a card or the token extensions, or return nothing when it
	 * is no regular file or neither command finds a token.
	 *
	 * @return At most one `(display name, path)` pair, naming [bridgePath].
	 */
	fun resolvePkcs11Libraries(): List<Pair<String, String>> {
		if (!File(bridgePath).isFile) return emptyList()

		val cards = runCommand("security", "list-smartcards")
		if (!cards.isNullOrBlank()) return listOf("macOS Smart Card (PC/SC)" to bridgePath)

		val extensions = runCommand("pluginkit", "-mAT", "com.apple.ctk.token")
			?.let { output -> EXTENSION_LINE.findAll(output).map { it.groupValues[1] }.toList() }
			.orEmpty()
		if (extensions.isEmpty()) return emptyList()
		return listOf("macOS CryptoTokenKit (${extensions.size} extension(s))" to bridgePath)
	}

	/**
	 * Run [command] with its standard error discarded and return what it printed, whatever its exit status, or
	 * `null` when it cannot start, fails to be read, or does not finish within [timeoutSeconds], in which case
	 * it is killed.
	 *
	 * Its output is read on a thread of its own while this one waits, so that output larger than a pipe holds
	 * cannot keep the command from finishing.
	 */
	private fun runCommand(vararg command: String): String? {
		val commandLine = command.joinToString(" ")
		val process = runCatching { startProcess(ProcessBuilder(*command).redirectError(Redirect.DISCARD)) }
			.getOrElse { error ->
				logger.debug(error) { "Could not start '$commandLine'" }
				return null
			}
		return try {
			val output = CompletableFuture.supplyAsync(
				{ process.inputStream.bufferedReader().use { it.readText() } },
				{ task -> thread(isDaemon = true, name = "pkcs11-ctk-${command.first()}") { task.run() } },
			)
			if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
				process.destroyForcibly()
				logger.warn {
					"'$commandLine' did not finish within $timeoutSeconds s; stopped it and took it as " +
						"finding no CryptoTokenKit token"
				}
				return null
			}
			output.get(timeoutSeconds, TimeUnit.SECONDS)
		} catch (error: Exception) {
			if (process.isAlive) process.destroyForcibly()
			logger.debug(error) { "Could not read what '$commandLine' printed" }
			null
		}
	}

	private companion object {
		val logger = KotlinLogging.logger {}

		/**
		 * How long `security` or `pluginkit` may run before it is killed, unless the constructor names another
		 * limit.
		 */
		const val DEFAULT_TIMEOUT_SECONDS = 5L

		/**
		 * Where macOS keeps the CryptoTokenKit bridge it ships for OpenSSH.
		 */
		const val SSH_KEYCHAIN_PATH = "/usr/lib/ssh-keychain.dylib"

		/**
		 * A line of `pluginkit` output that names an enabled extension, such as
		 * `+    com.apple.CryptoTokenKit.pivtoken(1.0)`, whose identifier it captures.
		 */
		val EXTENSION_LINE = Regex("""^\s*\+\s*(\S+)""", RegexOption.MULTILINE)
	}
}
