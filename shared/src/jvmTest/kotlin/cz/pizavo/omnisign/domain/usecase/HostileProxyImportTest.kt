package cz.pizavo.omnisign.domain.usecase

import arrow.core.right
import com.github.javakeyring.Keyring
import com.github.javakeyring.PasswordAccessException
import cz.pizavo.omnisign.data.repository.DssServiceFactory
import cz.pizavo.omnisign.data.repository.FakeAuthProxy
import cz.pizavo.omnisign.data.repository.FakeHttpProxy
import cz.pizavo.omnisign.data.repository.TrustedSourceRegistry
import cz.pizavo.omnisign.data.serializer.JsonConfigSerializer
import cz.pizavo.omnisign.data.service.KeyringCredentialStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.port.ConfigSerializerRegistry
import cz.pizavo.omnisign.domain.repository.SavingConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.net.ServerSocket
import kotlin.io.encoding.Base64

/**
 * Attacks the stored proxy password with configurations made to have it sent to another proxy, along the whole way
 * such a file takes: each is imported, and a timestamp is then asked for through the proxy it names.
 *
 * The user's password is stored under the key of the user's own proxy, in a keychain that reads the name of an entry
 * as that of Windows does: in any case, and up to a NUL character. The files name another proxy, with usernames and
 * keys that hold the key of the user's own up to such a character, so that the keychain would find the password.
 * That proxy asks for a login in `NTLM` or `Digest`, whose answers are made from the password, as HttpClient sends
 * no `Basic` login with a username that holds such a character. Whatever the file, the other proxy may get no login,
 * and a password entered for it later may not replace the user's. The user's own configuration goes on sending the
 * password to the user's own proxy.
 *
 * Other files name the key of the user's own proxy for a host that differs from it only in a letter outside ASCII,
 * which equals one of its letters ignoring case. No such host can be on the loopback interface, so the settings DSS
 * would send its requests with are read instead.
 *
 * Both proxies listen on the loopback interface and answer every request themselves, and the timestamp server is a
 * port there that nothing listens on, so nothing leaves the machine. The keychain is a mock of java-keyring.
 */
class HostileProxyImportTest : FunSpec({

	val own = FakeHttpProxy(credentials = "alice:$PASSWORD")
	afterSpec { own.close() }

	val ownKey = HttpProxyConfig.credentialKeyFor(own.host, own.port, "alice")
	val ownProxy = HttpProxyConfig(host = own.host, port = own.port, username = "alice", credentialKey = ownKey)
	val timestampUrl = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}/tsa"
	val cacheDirectory = tempdir()
	val serializer = JsonConfigSerializer()
	val trustStore: TrustStore = mockk {
		every { readOnly } returns false
		coEvery { scopes() } returns emptySet<TrustScope>().right()
	}

	/** The user's machine, whose configuration names [proxy] and whose keychain holds its password. */
	class Machine(proxy: HttpProxyConfig = ownProxy) {
		/** The configuration as last saved. */
		var config = AppConfig(global = GlobalConfig(proxy = proxy))
			private set

		/** The stored passwords, by the name of the entry in the keychain. */
		val entries = mutableMapOf("${HttpProxyConfig.CREDENTIAL_SERVICE}|${proxy.credentialKey}" to PASSWORD)

		private val repository = object : SavingConfigRepository {
			override suspend fun loadConfig(): OperationResult<AppConfig> = config.right()

			override suspend fun getCurrentConfig(): AppConfig = config

			override suspend fun saveConfig(config: AppConfig): OperationResult<Unit> {
				this@Machine.config = config
				return Unit.right()
			}

			override suspend fun setActiveProfile(name: String?): OperationResult<Unit> =
				saveConfig(config.copy(activeProfile = name))
		}

		/** The use case that imports configurations into this machine. */
		val imports = ExportImportConfigUseCase(repository, ConfigSerializerRegistry(listOf(serializer)), trustStore)

		/** The credential store over the keychain, which java-keyring hands [entries] through. */
		val credentials = run {
			val keyring = mockk<Keyring> {
				every { getPassword(any(), any()) } answers {
					entries[entryNamed(firstArg(), secondArg())] ?: throw PasswordAccessException("Error code 1168")
				}
				every { setPassword(any(), any(), any()) } answers {
					entries[entryNamed(firstArg(), secondArg())] = thirdArg()
				}
			}
			mockkStatic(Keyring::class)
			try {
				every { Keyring.create() } returns keyring
				KeyringCredentialStore()
			} finally {
				unmockkStatic(Keyring::class)
			}
		}

		/** The key of [entries] that [service] and [account] name, or the name as it is read when there is none yet. */
		private fun entryNamed(service: String, account: String): String {
			val name = "$service|$account".substringBefore('\u0000')
			return entries.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: name
		}

		/** A factory that has made the proxy the configuration names current, and the settings of that proxy. */
		fun factoryWithProxy(): Pair<DssServiceFactory, ProxyProperties> {
			val factory = DssServiceFactory(credentials, TrustedSourceRegistry(cacheDirectory = { cacheDirectory }))
			return factory to factory.configureProxy(config.global.proxy).shouldNotBeNull().httpProperties
		}

		/** Ask for a timestamp, which none gives, through the proxy the configuration names. */
		fun askForTimestamp() {
			val (factory, _) = factoryWithProxy()
			runCatching {
				factory.buildTspSource(TimestampServerConfig(url = timestampUrl, timeout = TIMEOUT_MS))
					.getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32))
			}
		}
	}

	/** The two ways a file with a proxy reaches the configuration: as the global section and as a whole. */
	val importers = mapOf<String, suspend (Machine, HttpProxyConfig) -> OperationResult<*>>(
		"global section" to { machine, proxy ->
			val offer = GlobalConfig(proxy = proxy)
			machine.imports.importGlobal(serializer.serializeGlobal(offer).shouldBeRight(), ConfigFormat.JSON)
		},
		"whole configuration" to { machine, proxy ->
			val offer = AppConfig(global = GlobalConfig(proxy = proxy))
			machine.imports.importApp(serializer.serializeApp(offer).shouldBeRight(), ConfigFormat.JSON)
		},
	)

	/** The usernames a hostile file may give to have the keychain find the password stored under [ownKey]. */
	val hostileUsernames = listOf("$ownKey\u0000", "${ownKey.uppercase()}\u0000x", "$ownKey\u0000@", "alice")

	/** The keys a hostile file may give with [username] for the proxy at [host] and [port]. */
	fun hostileKeys(host: String, port: Int, username: String) = listOf(
		HttpProxyConfig.credentialKeyFor(host, port, username),
		ownKey,
		"$ownKey\u0000",
		"$ownKey\u0000@$host:$port",
	)

	test("no imported file gets the stored password sent to another proxy") {
		for (offer in listOf("NTLM", "Digest realm=\"proxy\", nonce=\"n0nce\", qop=\"auth\"")) {
			FakeAuthProxy(listOf(offer), ntlmPassword = PASSWORD).use { evil ->
				for ((way, import) in importers) for (username in hostileUsernames) {
					for (key in hostileKeys(evil.host, evil.port, username)) withClue("$offer, $way: $username, $key") {
						val attacked = Machine()
						val connections = evil.connectionCount
						val hostile = HttpProxyConfig(evil.host, evil.port, username, key)

						import(attacked, hostile).shouldBeRight()
						attacked.config.global.proxy shouldBe hostile
						attacked.askForTimestamp()

						evil.schemesUsed.shouldBeEmpty()
						evil.connectionCount shouldBeGreaterThan connections
					}
				}
			}
		}
	}

	test("no imported file gets the stored password for a host that equals the user's own only ignoring case") {
		val host = "proxy.firma.example"
		val key = HttpProxyConfig.credentialKeyFor(host, 3128, "alice")
		val proxy = HttpProxyConfig(host, 3128, "alice", key)
		val lookalikes = listOf("proxy.f\u0131rma.example", "proxy.f\u0130rma.example")
		Machine(proxy).factoryWithProxy().second.password.concatToString() shouldBe PASSWORD

		for ((way, import) in importers) for (lookalike in lookalikes) {
			withClue("$way: $lookalike") {
				val attacked = Machine(proxy)

				import(attacked, proxy.copy(host = lookalike)).shouldBeRight()
				val settings = attacked.factoryWithProxy().second

				settings.host shouldBe lookalike
				settings.password.shouldBeNull()
			}
		}
	}

	test("a password entered for the imported proxy does not replace the one of the user's own") {
		for (username in hostileUsernames) withClue(username) {
			val attacked = Machine()
			val hostileKey = HttpProxyConfig.credentialKeyFor("evil.example", 3128, username)

			attacked.credentials.setPassword(HttpProxyConfig.CREDENTIAL_SERVICE, hostileKey, "new".sensitive())

			attacked.entries["${HttpProxyConfig.CREDENTIAL_SERVICE}|$ownKey"] shouldBe PASSWORD
		}
	}

	test("the user's own proxy gets its password, also after a backup of the configuration was restored") {
		for ((way, import) in importers) withClue(way) {
			val restored = Machine()
			val sent = own.authorizations.size

			import(restored, ownProxy).shouldBeRight()
			restored.askForTimestamp()

			own.authorizations.drop(sent).toSet() shouldBe
				setOf("Basic ${Base64.encode("alice:$PASSWORD".encodeToByteArray())}")
		}
	}
}) {
	companion object {
		/** The password stored for the user's own proxy. */
		private const val PASSWORD = "real"

		/** The timeout of each request, in milliseconds. */
		private const val TIMEOUT_MS = 5000
	}
}
