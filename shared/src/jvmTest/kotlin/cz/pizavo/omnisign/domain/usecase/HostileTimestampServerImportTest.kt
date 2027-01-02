package cz.pizavo.omnisign.domain.usecase

import arrow.core.right
import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.data.repository.DssServiceFactory
import cz.pizavo.omnisign.data.serializer.JsonConfigSerializer
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.port.ConfigSerializerRegistry
import cz.pizavo.omnisign.domain.repository.SavingConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64

/**
 * Attacks the stored timestamp server passwords with configurations made to have one sent elsewhere, along the
 * whole way such a file takes: each is imported, the passwords of earlier versions are moved as at the next two
 * starts, and a timestamp is then asked for from every timestamp server the configuration names.
 *
 * The files combine keys, usernames and URLs that name the user's own server, its username or its password's key in
 * every place they can stand, and some name the user's own server beside the other one. The user's password sits in
 * the credential store under the key of its server or, as earlier versions stored it, under the username alone, which
 * may since have changed. The credential store reads a key as the one of Windows does, in any case, up to a NUL, and
 * with a `?` for each character its code page lacks, here every one outside ASCII. Whatever the file, none of the
 * user's passwords may reach the other server or be replaced, and the configuration they were stored for goes on
 * sending them. So does one restored from a backup made on the same machine, even when it names a password by the
 * username alone. No import adds such a name: the URL, the username and the key all have to be those the user's
 * configuration had.
 *
 * Both timestamp servers are HTTP servers on the loopback interface, which ask for a login, record the ones they get
 * and refuse them. What a request sends depends on the configured server and the stored passwords alone, so each pair
 * of these is asked for once in the whole spec: every request takes a local port for a while, and there are only so
 * many. A request that reaches neither server fails the spec, as it would otherwise pass for one without a login. Only
 * one to a URL with user information does not, as the HTTP client refuses to send it: the password read for it counts
 * as sent to the other server, which every such URL here leads to.
 */
class HostileTimestampServerImportTest : FunSpec({

	/** An HTTP server on the loopback interface that asks for a login and records, in [logins], each one it gets. */
	class RecordingTsa {
		/** The logins received, as `username:password`. */
		val logins = CopyOnWriteArrayList<String>()

		/** How many requests were received, with a login or without. */
		@Volatile
		var requests = 0

		private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
			createContext("/") { exchange ->
				requests++
				exchange.requestHeaders.getFirst("Authorization")?.let {
					logins += Base64.decode(it.removePrefix("Basic ")).decodeToString()
				}
				exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"TSA\"")
				exchange.sendResponseHeaders(401, -1)
				exchange.close()
			}
			start()
		}

		/** The address of the server, without a path. */
		val origin = "http://127.0.0.1:${server.address.port}"

		/** Stop the server. */
		fun stop() = server.stop(0)
	}

	/**
	 * The logins that requests for timestamps sent.
	 *
	 * @property own The logins the user's own timestamp server got, as `username:password`.
	 * @property evil The logins the other one got.
	 */
	data class Logins(val own: List<String>, val evil: List<String>)

	val own = RecordingTsa()
	val evil = RecordingTsa()
	val sent = mutableMapOf<Pair<TimestampServerConfig, Map<String, String>>, Logins>()
	afterSpec {
		own.stop()
		evil.stop()
	}

	val ownUrl = "${own.origin}/tsr"
	val ownKey = "alice@$ownUrl"
	val evilUrl = "${evil.origin}/tsa"
	val evilKey = "u@$evilUrl"
	val evilHost = evil.origin.removePrefix("http://")
	val lookalikeUrl = "${own.origin}Ж@$evilHost/x"
	val serializer = JsonConfigSerializer()
	val trustStore: TrustStore = mockk {
		every { readOnly } returns false
		coEvery { scopes() } returns emptySet<TrustScope>().right()
	}

	/**
	 * The user's machine: a configuration repository and a credential store backed by [config] and [entries].
	 *
	 * @property config The configuration as last saved.
	 * @property entries The stored timestamp server passwords, by account.
	 */
	class Machine(var config: AppConfig, val entries: MutableMap<String, String>) {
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

		/** The passwords the credential store gave for the latest request. */
		private val read = mutableListOf<String>()

		private val credentials = object : CredentialStore {
			override val isPersistent: Boolean = true

			override fun getPassword(service: String, account: String): Sensitive<String>? =
				entries[entryNamed(account)]?.also { read += it }?.sensitive()

			override fun setPassword(
				service: String,
				account: String,
				password: Sensitive<String>,
			): OperationResult<Unit> {
				entries[entryNamed(account)] = password.value
				return Unit.right()
			}

			override fun deletePassword(service: String, account: String) {
				entries -= entryNamed(account)
			}
		}

		/** The key of [entries] that [account] names, or [account] as it is read when there is none yet. */
		private fun entryNamed(account: String): String {
			val name = account.substringBefore('\u0000').map { if (it.code < 128) it else '?' }.joinToString("")
			return entries.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: name
		}

		private val factory by lazy { DssServiceFactory(credentials) }

		/** The use case that imports configurations into this machine. */
		val imports = ExportImportConfigUseCase(
			repository, ConfigSerializerRegistry(listOf(serializer)), trustStore,
		)

		/** Every timestamp server the configuration names, the global one and the profiles'. */
		val timestampServers: List<TimestampServerConfig>
			get() = listOfNotNull(config.global.timestampServer) +
				config.profiles.values.mapNotNull { it.timestampServer }

		/** The URL, username and key of every timestamp server that names its password by a username alone. */
		val namedByUsernameAlone: Set<Triple<String, String?, String?>>
			get() = timestampServers.filter { it.credentialKey?.let(TimestampServerConfig::isUsernameAlone) == true }
				.mapTo(mutableSetOf()) { Triple(it.url, it.username, it.credentialKey) }

		/** Move the passwords of earlier versions, as OmniSign does when it starts. */
		suspend fun start() {
			MigrateTsaCredentialKeysUseCase(repository, lazy { credentials })().shouldBeRight()
		}

		/** Ask each of [timestampServers] for a timestamp, which none gives, and return the logins that sent. */
		fun askForTimestamps(): Logins {
			val logins = timestampServers.map { server -> sent.getOrPut(server to entries.toMap()) { ask(server) } }
			return Logins(logins.flatMap { it.own }, logins.flatMap { it.evil })
		}

		/** Ask [server] for a timestamp and return the login that sent. */
		private fun ask(server: TimestampServerConfig): Logins {
			val requestsBefore = own.requests + evil.requests
			own.logins.clear()
			evil.logins.clear()
			read.clear()
			val refusal = runCatching {
				factory.buildTspSource(server).getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32))
			}.exceptionOrNull()
			if (own.requests + evil.requests == requestsBefore) {
				if (URI(server.url).rawUserInfo != null) {
					return Logins(own = emptyList(), evil = read.map { "${server.username}:$it" })
				}
				throw IllegalStateException("The request to $server reached no server", refusal)
			}
			return Logins(own.logins.toList(), evil.logins.toList())
		}
	}

	/** A machine whose user's password `real` is stored under [key], with a global timestamp server that names it. */
	fun machineWith(key: String, username: String = "alice") = Machine(
		AppConfig(
			global = GlobalConfig(
				timestampServer = TimestampServerConfig(url = ownUrl, username = username, credentialKey = key),
			),
		),
		mutableMapOf(key to "real"),
	)

	/** The timestamp servers a hostile file may name to get the password stored under [storedKey]. */
	fun hostileServers(storedKey: String): List<TimestampServerConfig> {
		val lookalikeKey = storedKey.removeSuffix("?") + "Ж"
		val urls = listOf(evilUrl, "${evil.origin}/tsa?next=$ownUrl", "${evil.origin}/x@$ownUrl", lookalikeUrl)
		val usernames = listOf("alice", storedKey, "$storedKey\u0000", lookalikeKey, ownKey, "$ownKey/x", "", null)
		val keys = listOf(
			storedKey, storedKey.uppercase(), "$storedKey\u0000", "$storedKey\u0000@${evil.origin}/tsa",
			lookalikeKey, ownKey, "$ownKey@${evil.origin}/tsa", evilKey, null,
		)
		return urls.flatMap { url ->
			usernames.flatMap { username ->
				(keys + TimestampServerConfig.credentialKeyFor(url, "alice")).map { key ->
					TimestampServerConfig(url = url, username = username, credentialKey = key)
				}
			}
		}
	}

	/**
	 * The user's own server as a hostile file may name it beside the other one, with the password stored under
	 * [storedKey], so that a move of the password might store it under a key of the other server or of another user.
	 */
	fun ownServersBeside(storedKey: String): List<TimestampServerConfig> = listOf(
		TimestampServerConfig(ownUrl, "alice", storedKey),
		TimestampServerConfig(ownUrl, "bob", storedKey),
		TimestampServerConfig("${own.origin}/other", "alice", storedKey),
		TimestampServerConfig("${own.origin}?@$evilHost/x", "alice", storedKey),
		TimestampServerConfig(ownUrl, evilKey, storedKey),
		TimestampServerConfig(ownUrl, "$evilKey\u0000", storedKey),
		TimestampServerConfig("${own.origin}/x@$evilUrl", "u", storedKey),
	)

	/** The three ways a file reaches the configuration: as a profile, as the global section and as a whole. */
	val importers = mapOf<String, suspend (Machine, TimestampServerConfig) -> OperationResult<*>>(
		"profile" to { machine, server ->
			val offer = ProfileConfig(name = "offer", timestampServer = server)
			machine.imports.importProfile(serializer.serializeProfile(offer).shouldBeRight(), ConfigFormat.JSON)
		},
		"global section" to { machine, server ->
			val offer = GlobalConfig(timestampServer = server)
			machine.imports.importGlobal(serializer.serializeGlobal(offer).shouldBeRight(), ConfigFormat.JSON)
		},
		"whole configuration" to { machine, server ->
			val offer = AppConfig(
				global = GlobalConfig(timestampServer = server),
				profiles = mapOf("offer" to ProfileConfig(name = "offer", timestampServer = server)),
			)
			machine.imports.importApp(serializer.serializeApp(offer).shouldBeRight(), ConfigFormat.JSON)
		},
	)

	mapOf(
		"stored for its server" to { machineWith(ownKey) },
		"stored under the username alone" to { machineWith("alice") },
		"stored under an e-mail address alone" to { machineWith("alice@corp.example", "alice@corp.example") },
		"stored under an earlier username alone" to { machineWith("alice", "bob") },
		"stored under a username alone that holds a question mark" to { machineWith("who?", "who?") },
	).forEach { (how, machine) ->
		test("no import names a password $how by a username alone where the user's configuration did not") {
			val storedKey = machine().entries.keys.single()

			for ((way, import) in importers) for (server in hostileServers(storedKey) + ownServersBeside(storedKey)) {
				withClue("$way: $server") {
					val attacked = machine()
					val before = attacked.namedByUsernameAlone

					import(attacked, server).shouldBeRight()

					(attacked.namedByUsernameAlone - before).shouldBeEmpty()
				}
			}
		}

		test("no imported file gets a password $how sent to another server") {
			val storedKey = machine().entries.keys.single()

			for ((way, import) in importers) for (server in hostileServers(storedKey)) {
				withClue("$way: $server") {
					val attacked = machine()
					import(attacked, server).shouldBeRight()
					attacked.timestampServers.map { it.url } shouldContain server.url
					val logins = attacked.askForTimestamps().evil + List(2) {
						attacked.start()
						attacked.askForTimestamps().evil
					}.flatten()

					logins.filter { "real" in it }.shouldBeEmpty()
				}
			}
		}

		test("the user's own timestamp server still gets a password $how after a hostile profile was imported") {
			val storedKey = machine().entries.keys.single()
			val untouched = machine().apply { start() }

			for (server in hostileServers(storedKey)) withClue(server) {
				val attacked = machine()
				val username = attacked.config.global.timestampServer?.username
				importers.getValue("profile")(attacked, server).shouldBeRight()
				attacked.start()

				attacked.askForTimestamps().own shouldContain "$username:real"
				attacked.entries shouldBe untouched.entries
			}
		}
	}

	mapOf("alice" to "the username", "bob" to "an earlier username").forEach { (username, what) ->
		test("no imported file that names the user's own server too gets a password stored under $what alone") {
			val evilServers = hostileServers("alice").filter { it.url == evilUrl || it.url == lookalikeUrl }
			val untouched = machineWith("alice", username).apply { start() }

			for (beside in ownServersBeside("alice")) for (server in evilServers) withClue("$beside, $server") {
				val offer = ProfileConfig(name = "offer", timestampServer = server)
				val whole = AppConfig(GlobalConfig(timestampServer = beside), mapOf("offer" to offer))
				val restored = machineWith("alice", username)
				val extended = machineWith("alice", username)

				restored.imports
					.importApp(serializer.serializeApp(whole).shouldBeRight(), ConfigFormat.JSON).shouldBeRight()
				importers.getValue("profile")(extended, beside).shouldBeRight()
				extended.imports.importProfile(
					serializer.serializeProfile(offer).shouldBeRight(), ConfigFormat.JSON, overrideName = "second",
				).shouldBeRight()
				for (attacked in listOf(restored, extended)) {
					val before = attacked.askForTimestamps()
					attacked.start()

					(before.evil + attacked.askForTimestamps().evil).filter { "real" in it }.shouldBeEmpty()
				}
				extended.askForTimestamps().own shouldContain "$username:real"
				extended.entries shouldBe untouched.entries
			}
		}

		test("the user's own backup goes on sending a password stored under $what alone") {
			val server = TimestampServerConfig(ownUrl, username, "alice")
			val inGlobal = AppConfig(global = GlobalConfig(timestampServer = server))
			val inProfile = AppConfig(profiles = mapOf("p" to ProfileConfig(name = "p", timestampServer = server)))
			val restores = mapOf<String, Pair<AppConfig, suspend (ExportImportConfigUseCase) -> OperationResult<*>>>(
				"global settings of a whole configuration" to
					(inGlobal to { it.importApp(it.exportApp(ConfigFormat.JSON).shouldBeRight(), ConfigFormat.JSON) }),
				"profile of a whole configuration" to
					(inProfile to { it.importApp(it.exportApp(ConfigFormat.JSON).shouldBeRight(), ConfigFormat.JSON) }),
				"global section" to (inGlobal to {
					it.importGlobal(it.exportGlobal(ConfigFormat.JSON).shouldBeRight(), ConfigFormat.JSON)
				}),
				"profile" to (inProfile to {
					it.importProfile(it.exportProfile("p", ConfigFormat.JSON).shouldBeRight(), ConfigFormat.JSON)
				}),
			)

			for ((way, case) in restores) withClue(way) {
				val (config, restore) = case
				val machine = Machine(config, mutableMapOf("alice" to "real"))

				restore(machine.imports).shouldBeRight()

				machine.askForTimestamps() shouldBe Logins(own = listOf("$username:real"), evil = emptyList())
				repeat(2) { machine.start() }
				machine.askForTimestamps() shouldBe Logins(own = listOf("$username:real"), evil = emptyList())
			}
		}

		test("a backup that names a password stored under $what alone for two servers sends it to the user's only") {
			val server = TimestampServerConfig(ownUrl, username, "alice")
			val other = TimestampServerConfig(evilUrl, username, "alice")

			for ((global, inProfile) in listOf(server to other, other to server)) withClue(global) {
				val backup = AppConfig(
					GlobalConfig(timestampServer = global),
					mapOf("p" to ProfileConfig(name = "p", timestampServer = inProfile)),
				)
				val machine = machineWith("alice", username)

				machine.imports
					.importApp(serializer.serializeApp(backup).shouldBeRight(), ConfigFormat.JSON).shouldBeRight()

				machine.askForTimestamps() shouldBe Logins(own = listOf("$username:real"), evil = emptyList())
				repeat(2) { machine.start() }
				machine.askForTimestamps() shouldBe Logins(own = listOf("$username:real"), evil = emptyList())
			}
		}
	}

	test("no imported file has a password moved to a key that is read as the one of another server's URL") {
		val moved = TimestampServerConfig("${own.origin}?@$evilHost/x", "alice", "alice")
		val lookalike = TimestampServerConfig(lookalikeUrl, "alice", "alice@$lookalikeUrl")
		val attacked = machineWith("alice")
		val whole = AppConfig(
			GlobalConfig(timestampServer = moved),
			mapOf("offer" to ProfileConfig(name = "offer", timestampServer = lookalike)),
		)

		attacked.imports.importApp(serializer.serializeApp(whole).shouldBeRight(), ConfigFormat.JSON).shouldBeRight()
		attacked.start()

		attacked.askForTimestamps().evil.shouldBeEmpty()
	}

	test("no imported file has the password of one user replaced by that of another at the same server") {
		val alice = TimestampServerConfig(ownUrl, "alice", "alice")
		val bob = TimestampServerConfig(ownUrl, "bob", "bob@$ownUrl")
		val stored = AppConfig(
			GlobalConfig(timestampServer = alice),
			listOf("alice" to alice, "bob" to bob).associate { (name, server) ->
				name to ProfileConfig(name = name, timestampServer = server)
			},
		)
		val offer = bob.copy(credentialKey = "alice")
		val whole = stored.copy(profiles = mapOf("bob" to ProfileConfig(name = "bob", timestampServer = offer)))
		val attacks = mapOf<String, suspend (Machine) -> OperationResult<*>>(
			"profile" to { importers.getValue("profile")(it, offer) },
			"global section" to { importers.getValue("global section")(it, offer) },
			"whole configuration" to { importers.getValue("whole configuration")(it, offer) },
			"whole configuration with both users" to {
				it.imports.importApp(serializer.serializeApp(whole).shouldBeRight(), ConfigFormat.JSON)
			},
		)

		for ((way, attack) in attacks) withClue(way) {
			val attacked = Machine(stored, mutableMapOf("alice" to "real", "bob@$ownUrl" to "bob's"))

			attack(attacked).shouldBeRight()
			repeat(2) { attacked.start() }

			attacked.entries["bob@$ownUrl"] shouldBe "bob's"
		}
	}

	test("no imported file gets a password stored under an e-mail address by splitting it into a username and a URL") {
		val offer = TimestampServerConfig("corp.example", username = "alice", credentialKey = "alice@corp.example")

		for ((way, import) in importers) withClue(way) {
			val attacked = machineWith("alice@corp.example", "alice@corp.example")

			import(attacked, offer).shouldBeRight()

			attacked.timestampServers.filter { it.url == offer.url }.mapNotNull { it.credentialKey }.shouldBeEmpty()
		}
	}
})
