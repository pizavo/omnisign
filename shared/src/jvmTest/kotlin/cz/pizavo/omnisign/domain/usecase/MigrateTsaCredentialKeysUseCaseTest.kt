package cz.pizavo.omnisign.domain.usecase

import arrow.core.left
import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.repository.FileConfigRepository
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.savingConfigRepository
import cz.pizavo.omnisign.domain.service.CredentialStore
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.slf4j.LoggerFactory
import kotlin.io.path.writeText

/**
 * Behavioral tests for [MigrateTsaCredentialKeysUseCase], which moves timestamp server passwords that earlier
 * versions stored under the username alone to the key of their server and username.
 *
 * Each test runs the migration against a configuration repository and a credential store that are mocks backed by a
 * configuration and a map of entries, and reads what the migration saved and stored. A password moves, and its old
 * entry is deleted, only once a saved configuration names the new key and none names the old, which one with no
 * username, left on the old key, still does; a key that configurations on different servers share is named only by
 * those on the server it names, and by none of them when it names no server, with no credential store opened, and a
 * warning lists those that lost it; a key that names a server is never moved, not even when it is the username; a
 * password is never stored under a key that is not one of its server alone; an entry the migration did not move is
 * never deleted; and the credential store is opened only when there is a password to move.
 */
class MigrateTsaCredentialKeysUseCaseTest : FunSpec({

	val tsa = "https://tsa.example.com/tsr"
	val sameServer = "https://TSA.example.com:443/other"
	val otherServer = "https://other.example.com/tsr"

	/**
	 * A timestamp server at [url] whose password [username] stored under [key], by default the username alone, as
	 * earlier versions did.
	 */
	fun server(url: String, username: String = "u", key: String? = username): TimestampServerConfig =
		TimestampServerConfig(url = url, username = username, credentialKey = key)

	/**
	 * The configuration and credential store one test runs the migration against: mocks backed by [config] and
	 * [entries], so that the test reads what the migration saved and stored.
	 *
	 * @property config The configuration the repository holds; a save replaces it.
	 * @property entries The passwords the credential store holds under the timestamp server service, by account.
	 */
	class Host(var config: AppConfig, val entries: MutableMap<String, String> = mutableMapOf()) {
		/** How many times the migration opened the credential store. */
		var storeOpened = 0

		/** What the credential store answers when asked whether it keeps passwords beyond the process. */
		var persistent = true

		/** Whether the credential store refuses every password, as a keyring that stays locked does. */
		var refusesPasswords = false

		/** The accounts whose password the credential store does not give back, though it holds one. */
		var unreadableKeys = emptySet<String>()

		/** The accounts the credential store refuses to store a password under. */
		var refusedKeys = emptySet<String>()

		/** Whether a save of the configuration fails. */
		var saveFails = false

		/** The configuration every read after the first gives, as one the CLI saved while the migration ran. */
		var changedMeanwhile: AppConfig? = null

		/** What the read just before the save fails with, when the configuration cannot be read then. */
		var unreadableAtSave: ConfigurationError? = null

		private val repository: ConfigRepository = savingConfigRepository {
			coEvery { getCurrentConfig() } answers { config }
			coEvery { loadConfig() } answers { unreadableAtSave?.left() ?: (changedMeanwhile ?: config).right() }
			coEvery { saveConfig(any()) } answers {
				if (saveFails) {
					ConfigurationError.saveFailed(details = "disk full").left()
				} else {
					config = firstArg()
					Unit.right()
				}
			}
		}

		private val store: CredentialStore = mockk {
			every { isPersistent } answers { persistent }
			every { getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, any()) } answers {
				secondArg<String>().takeIf { it !in unreadableKeys }?.let { entries[it]?.sensitive() }
			}
			every { setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, any(), any()) } answers {
				if (refusesPasswords || secondArg<String>() in refusedKeys) {
					ConfigurationError.passwordStoreFailed("The keyring is locked").left()
				} else {
					entries[secondArg()] = thirdArg<Sensitive<String>>().value
					Unit.right()
				}
			}
			every { deletePassword(TimestampServerConfig.CREDENTIAL_SERVICE, any()) } answers {
				entries.remove(secondArg<String>())
				Unit
			}
		}

		/**
		 * Run the migration once against this host.
		 */
		suspend fun migrate(): OperationResult<Int> = migration()()

		/**
		 * Run [MigrateTsaCredentialKeysUseCase.unshare] once against this host.
		 */
		suspend fun unshare(): OperationResult<Unit> = migration().unshare()

		/**
		 * A migration over this host's repository and a credential store that counts how often it is opened.
		 */
		private fun migration() = MigrateTsaCredentialKeysUseCase(
			repository,
			lazy {
				storeOpened++
				store
			},
		)
	}

	/** Run [block] and return the messages the migration logged meanwhile, down to DEBUG, each with its level. */
	suspend fun loggedDuring(block: suspend () -> Unit): List<Pair<Level, String>> {
		val logger = LoggerFactory.getLogger(MigrateTsaCredentialKeysUseCase::class.java.name) as Logger
		val previousLevel = logger.level
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		logger.level = Level.DEBUG
		try {
			block()
		} finally {
			logger.level = previousLevel
			logger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.map { it.level to it.formattedMessage }
	}

	test("moves a password stored under the username alone to the key of its server and username") {
		val host = Host(AppConfig(global = GlobalConfig(timestampServer = server(tsa))), mutableMapOf("u" to "pw"))

		host.migrate().shouldBeRight() shouldBe 1

		host.config.global.timestampServer?.credentialKey shouldBe "u@$tsa"
		host.entries shouldBe mapOf("u@$tsa" to "pw")
	}

	test("gives each configuration on the same server a key of its own, a profile's included") {
		val host = Host(
			AppConfig(
				global = GlobalConfig(timestampServer = server(tsa)),
				profiles = mapOf("work" to ProfileConfig(name = "work", timestampServer = server(sameServer))),
			),
			mutableMapOf("u" to "pw"),
		)

		host.migrate().shouldBeRight() shouldBe 2

		host.config.global.timestampServer?.credentialKey shouldBe "u@$tsa"
		host.config.profiles.getValue("work").timestampServer?.credentialKey shouldBe "u@$sameServer"
		host.entries shouldBe mapOf("u@$tsa" to "pw", "u@$sameServer" to "pw")
	}

	test("moves a configuration that names another's username as its key with it, to the key of its own username") {
		val host = Host(
			AppConfig(
				global = GlobalConfig(timestampServer = server(tsa)),
				profiles = mapOf(
					"renamed" to ProfileConfig(name = "renamed", timestampServer = server(sameServer, "v", key = "u")),
				),
			),
			mutableMapOf("u" to "pw"),
		)

		host.migrate().shouldBeRight() shouldBe 2

		host.config.global.timestampServer?.credentialKey shouldBe "u@$tsa"
		host.config.profiles.getValue("renamed").timestampServer?.credentialKey shouldBe "v@$sameServer"
		host.entries shouldBe mapOf("u@$tsa" to "pw", "v@$sameServer" to "pw")
	}

	test("leaves a configuration with no username on the old key, whose entry then stays") {
		val anonymous = TimestampServerConfig(url = sameServer, credentialKey = "u")
		val host = Host(
			AppConfig(
				global = GlobalConfig(timestampServer = server(tsa)),
				profiles = mapOf("anonymous" to ProfileConfig(name = "anonymous", timestampServer = anonymous)),
			),
			mutableMapOf("u" to "pw"),
		)

		host.migrate().shouldBeRight() shouldBe 1

		host.config.global.timestampServer?.credentialKey shouldBe "u@$tsa"
		host.config.profiles.getValue("anonymous").timestampServer?.credentialKey shouldBe "u"
		host.entries shouldBe mapOf("u" to "pw", "u@$tsa" to "pw")
	}

	test("names a password that configurations on different servers share in none of them, keeps it, and says so") {
		val host = Host(
			AppConfig(
				global = GlobalConfig(timestampServer = server(tsa)),
				profiles = mapOf("work" to ProfileConfig(name = "work", timestampServer = server(otherServer))),
			),
			mutableMapOf("u" to "pw"),
		)

		val logged = loggedDuring { host.migrate().shouldBeRight() shouldBe 0 }

		host.config.global.timestampServer?.credentialKey.shouldBeNull()
		host.config.profiles.getValue("work").timestampServer?.credentialKey.shouldBeNull()
		host.entries shouldBe mapOf("u" to "pw")
		host.storeOpened shouldBe 0
		val (level, message) = logged.single()
		level shouldBe Level.WARN
		message shouldContain "shared the password stored for 'u': the global configuration ($tsa), " +
			"profile 'work' ($otherServer). As it cannot be told whose it is, none of them uses it any more"
	}

	test("names a key that configurations on different servers share in none of them, whoever's username it is") {
		val host = Host(
			AppConfig(
				global = GlobalConfig(timestampServer = server(tsa, "a", key = "old")),
				profiles = mapOf(
					"work" to ProfileConfig(name = "work", timestampServer = server(otherServer, "b", "old")),
				),
			),
			mutableMapOf("old" to "pw"),
		)

		val logged = loggedDuring { host.migrate().shouldBeRight() shouldBe 0 }

		host.config.global.timestampServer?.credentialKey.shouldBeNull()
		host.config.profiles.getValue("work").timestampServer?.credentialKey.shouldBeNull()
		host.entries shouldBe mapOf("old" to "pw")
		host.storeOpened shouldBe 0
		logged.single().second shouldContain "shared the password stored for 'old'"
	}

	test("leaves a key that names its server with those on it, and takes it from those on another, saying so") {
		val key = "u@$tsa"
		val config = AppConfig(
			global = GlobalConfig(timestampServer = server(tsa, key = key)),
			profiles = mapOf(
				"evil" to ProfileConfig(name = "evil", timestampServer = server(otherServer, key = key)),
				"renamed" to ProfileConfig(name = "renamed", timestampServer = server(sameServer, "v", key)),
				"worse" to ProfileConfig(name = "worse", timestampServer = server(otherServer, key, key)),
			),
		)
		val migrations = listOf<suspend (Host) -> Unit>(
			{ it.migrate().shouldBeRight() },
			{ it.unshare().shouldBeRight() },
		)

		migrations.forEach { migration ->
			val host = Host(config, mutableMapOf(key to "pw"))

			val logged = loggedDuring { migration(host) }

			host.config.global shouldBe config.global
			host.config.profiles.mapValues { it.value.timestampServer?.credentialKey } shouldBe
				mapOf("evil" to null, "renamed" to key, "worse" to null)
			host.entries shouldBe mapOf(key to "pw")
			host.storeOpened shouldBe 0
			val (level, message) = logged.single()
			level shouldBe Level.WARN
			message shouldBe "The timestamp server password stored for '$key' belongs to another server than those " +
				"of profile 'evil' ($otherServer), profile 'worse' ($otherServer), so they no longer name it; enter " +
				"each one's password again."
		}
	}

	test("takes a key that names a server from every configuration on different servers when none is on that one") {
		val key = "u@https://third.example.com"
		val host = Host(
			AppConfig(
				global = GlobalConfig(timestampServer = server(tsa, key = key)),
				profiles = mapOf(
					"work" to ProfileConfig(name = "work", timestampServer = server(otherServer, key = key)),
				),
			),
		)

		host.migrate().shouldBeRight() shouldBe 0

		host.config.global.timestampServer?.credentialKey.shouldBeNull()
		host.config.profiles.getValue("work").timestampServer?.credentialKey.shouldBeNull()
	}

	test("moves no password whose key names a server, though the key is the username, or holds a NUL") {
		listOf("u@$otherServer", "u\u0000").forEach { key ->
			val config = AppConfig(global = GlobalConfig(timestampServer = server(tsa, username = key)))
			val host = Host(config, mutableMapOf(key to "pw"))

			host.migrate().shouldBeRight() shouldBe 0

			host.config shouldBe config
			host.entries shouldBe mapOf(key to "pw")
			host.storeOpened shouldBe 0
		}
	}

	test("leaves a configuration whose username or URL would put another server in its new key on the old key") {
		val odd = mapOf(
			"username" to server(sameServer, "v@$otherServer", key = "u"),
			"terminated" to server(sameServer, "v@$otherServer\u0000", key = "u"),
			"path" to server("https://tsa.example.com/x@$otherServer", "v", key = "u"),
		).mapValues { (name, server) -> ProfileConfig(name = name, timestampServer = server) }
		val config = AppConfig(global = GlobalConfig(timestampServer = server(tsa)), profiles = odd)
		val host = Host(config, mutableMapOf("u" to "pw"))

		host.migrate().shouldBeRight() shouldBe 1

		host.config shouldBe config.copy(global = GlobalConfig(timestampServer = server(tsa, key = "u@$tsa")))
		host.entries shouldBe mapOf("u" to "pw", "u@$tsa" to "pw")
	}

	test("opens no credential store for a password whose new key would hold another server") {
		val config = AppConfig(
			global = GlobalConfig(timestampServer = server("https://tsa.example.com/x@$otherServer")),
			profiles = mapOf("v" to ProfileConfig(name = "v", timestampServer = server(tsa, "v", key = "u"))),
		)
		val host = Host(config, mutableMapOf("u" to "pw"))

		host.migrate().shouldBeRight() shouldBe 0

		host.config shouldBe config
		host.entries shouldBe mapOf("u" to "pw")
		host.storeOpened shouldBe 0
	}

	test("names a password shared across servers in none of them while the store keeps passwords in memory only") {
		val host = Host(
			AppConfig(
				global = GlobalConfig(timestampServer = server(tsa)),
				profiles = mapOf(
					"work" to ProfileConfig(name = "work", timestampServer = server(otherServer)),
					"solo" to ProfileConfig(name = "solo", timestampServer = server(tsa, "v")),
				),
			),
			mutableMapOf("u" to "pw", "v" to "pv"),
		).apply { persistent = false }

		host.migrate().shouldBeRight() shouldBe 0

		host.config.global.timestampServer?.credentialKey.shouldBeNull()
		host.config.profiles.getValue("work").timestampServer?.credentialKey.shouldBeNull()
		host.config.profiles.getValue("solo").timestampServer?.credentialKey shouldBe "v"
		host.entries shouldBe mapOf("u" to "pw", "v" to "pv")
	}

	test("unshare names a password shared across servers in none of them, and moves no other, opening no store") {
		val host = Host(
			AppConfig(
				global = GlobalConfig(timestampServer = server(tsa)),
				profiles = mapOf(
					"work" to ProfileConfig(name = "work", timestampServer = server(otherServer)),
					"solo" to ProfileConfig(name = "solo", timestampServer = server(tsa, "v")),
				),
			),
			mutableMapOf("u" to "pw", "v" to "pv"),
		)

		val logged = loggedDuring { host.unshare().shouldBeRight() }

		host.config.global.timestampServer?.credentialKey.shouldBeNull()
		host.config.profiles.getValue("work").timestampServer?.credentialKey.shouldBeNull()
		host.config.profiles.getValue("solo").timestampServer?.credentialKey shouldBe "v"
		host.entries shouldBe mapOf("u" to "pw", "v" to "pv")
		host.storeOpened shouldBe 0
		logged.single().second shouldContain "shared the password stored for 'u'"
	}

	test("unshare saves nothing when no password is shared across servers") {
		val config = AppConfig(global = GlobalConfig(timestampServer = server(tsa)))
		val host = Host(config, mutableMapOf("u" to "pw")).apply { saveFails = true }

		host.unshare().shouldBeRight()

		host.config shouldBe config
		host.storeOpened shouldBe 0
	}

	test("opens no credential store when no configuration names a key of the old form") {
		val config = AppConfig(
			global = GlobalConfig(timestampServer = server(tsa, key = "u@$tsa")),
			profiles = mapOf(
				"custom" to ProfileConfig(name = "custom", timestampServer = server(tsa, key = "custom")),
				"open" to ProfileConfig(name = "open", timestampServer = server(tsa, key = null)),
			),
		)
		val host = Host(config)

		host.migrate().shouldBeRight() shouldBe 0

		host.storeOpened shouldBe 0
		host.config shouldBe config
	}

	test("moves nothing while the credential store keeps passwords in memory only") {
		val config = AppConfig(global = GlobalConfig(timestampServer = server(tsa)))
		val host = Host(config, mutableMapOf("u" to "pw")).apply { persistent = false }

		host.migrate().shouldBeRight() shouldBe 0

		host.config shouldBe config
		host.entries shouldBe mapOf("u" to "pw")
	}

	test("leaves a key in place, still named, when its password cannot be read or stored under the new key") {
		val config = AppConfig(global = GlobalConfig(timestampServer = server(tsa)))
		val unreadable = Host(config)
		val refused = Host(config, mutableMapOf("u" to "pw")).apply { refusesPasswords = true }

		val unreadableLogged = loggedDuring { unreadable.migrate().shouldBeRight() shouldBe 0 }
		val refusedLogged = loggedDuring { refused.migrate().shouldBeRight() shouldBe 0 }

		unreadable.config shouldBe config
		refused.config shouldBe config
		refused.entries shouldBe mapOf("u" to "pw")
		unreadableLogged.single() shouldBe
			(Level.INFO to "The timestamp server password stored for 'u' could not be read; it is moved later")
		val (level, message) = refusedLogged.single()
		level shouldBe Level.WARN
		message shouldContain "stored for 'u' stays there, as it could not be stored for 'u@$tsa': "
		message shouldContain " (The keyring is locked)"
	}

	test("the log names each configuration and its server without the credentials in the server's URL") {
		val secretUrl = "https://user:secret@host/path?key=token#x"
		val shownUrl = "https://...@host/path?..."
		val foreignKey = "u@https://user:secret@third.example.com/path?key=token"
		val secretServer = AppConfig(global = GlobalConfig(timestampServer = server(secretUrl)))
		val refused = Host(secretServer, mutableMapOf("u" to "pw")).apply { refusesPasswords = true }
		val shared = Host(
			secretServer.copy(profiles = mapOf("work" to ProfileConfig(name = "work", timestampServer = server(tsa)))),
			mutableMapOf("u" to "pw"),
		)
		val foreign = Host(
			AppConfig(
				global = GlobalConfig(timestampServer = server(secretUrl, key = foreignKey)),
				profiles = mapOf(
					"work" to ProfileConfig(name = "work", timestampServer = server(tsa, key = foreignKey)),
				),
			),
		)

		val refusedLogged = loggedDuring { refused.migrate().shouldBeRight() }.single().second
		val sharedLogged = loggedDuring { shared.migrate().shouldBeRight() }.single().second
		val foreignLogged = loggedDuring { foreign.migrate().shouldBeRight() }.single().second

		refusedLogged shouldContain "stored for 'u' stays there, as it could not be stored for 'u@$shownUrl': "
		sharedLogged shouldContain "for 'u': the global configuration ($shownUrl), profile 'work' ($tsa). As it"
		foreignLogged shouldContain "stored for 'u@https://...@third.example.com/path?...' belongs to another server " +
			"than those of the global configuration ($shownUrl), profile 'work' ($tsa), so"
		(refusedLogged + sharedLogged + foreignLogged).let { logged ->
			listOf("secret", "token", "#x").forEach { logged shouldNotContain it }
		}
	}

	test("the log writes a line break in a username or a profile's name as an escape, so that it starts no line") {
		val config = AppConfig(global = GlobalConfig(timestampServer = server(tsa, "u\nWARN")))
		val host = Host(config, mutableMapOf("u\nWARN" to "pw"))
		val work = ProfileConfig(name = "wo\nrk", timestampServer = server(otherServer, "u\nWARN"))
		val shared = Host(config.copy(profiles = mapOf(work.name to work)))

		loggedDuring { shared.unshare().shouldBeRight() }.single().second shouldContain
			"for 'u\\u000aWARN': the global configuration ($tsa), profile 'wo\\u000ark' ($otherServer). As it"
		val unreadable = loggedDuring { Host(config).migrate().shouldBeRight() }.single().second
		val refused = loggedDuring { host.apply { refusesPasswords = true }.migrate().shouldBeRight() }.single().second

		unreadable shouldContain "stored for 'u\\u000aWARN' could not be read"
		refused shouldContain "stored for 'u\\u000aWARN' stays there, as it could not be stored for 'u\\u000aWARN@$tsa'"
	}

	test("deletes only the entries it moved, not one it could not move that a change made meanwhile left unnamed") {
		val config = AppConfig(
			global = GlobalConfig(timestampServer = server(tsa)),
			profiles = mapOf(
				"unreadable" to ProfileConfig(name = "unreadable", timestampServer = server(otherServer, "v")),
				"refused" to ProfileConfig(name = "refused", timestampServer = server(otherServer, "w")),
			),
		)
		val host = Host(config, mutableMapOf("u" to "pu", "v" to "pv", "w" to "pw")).apply {
			unreadableKeys = setOf("v")
			refusedKeys = setOf("w@$otherServer")
			changedMeanwhile = config.copy(profiles = emptyMap())
		}

		host.migrate().shouldBeRight() shouldBe 1

		host.config shouldBe AppConfig(global = GlobalConfig(timestampServer = server(tsa, key = "u@$tsa")))
		host.entries shouldBe mapOf("u@$tsa" to "pu", "v" to "pv", "w" to "pw")
	}

	test("leaves a timestamp server that changed while the migration ran as it now is") {
		val config = AppConfig(global = GlobalConfig(timestampServer = server(tsa)))
		val changed = AppConfig(global = GlobalConfig(timestampServer = server(tsa).copy(timeout = 5000)))
		val host = Host(config, mutableMapOf("u" to "pw")).apply { changedMeanwhile = changed }

		host.migrate().shouldBeRight() shouldBe 0

		host.config shouldBe changed
		host.entries["u"] shouldBe "pw"
	}

	test("keeps an old entry that a configuration changed meanwhile still names") {
		val work = ProfileConfig(name = "work", timestampServer = server(sameServer))
		val config = AppConfig(global = GlobalConfig(timestampServer = server(tsa)), profiles = mapOf("work" to work))
		val changed = config.copy(
			profiles = mapOf("work" to work.copy(timestampServer = server(sameServer).copy(timeout = 5000))),
		)
		val host = Host(config, mutableMapOf("u" to "pw")).apply { changedMeanwhile = changed }

		host.migrate().shouldBeRight() shouldBe 1

		host.config.global.timestampServer?.credentialKey shouldBe "u@$tsa"
		host.config.profiles.getValue("work").timestampServer?.credentialKey shouldBe "u"
		host.entries["u"] shouldBe "pw"
	}

	test("saves nothing and keeps every old entry when the configuration cannot be read just before the save") {
		val config = AppConfig(GlobalConfig(timestampServer = server(tsa)))
		val host = Host(config, mutableMapOf("u" to "pw"))
		val unreadable = ConfigurationError.unreadable("/home/alice/.config/omnisign/config.json")
		host.unreadableAtSave = unreadable

		host.migrate().shouldBeLeft() shouldBe unreadable

		host.config shouldBe config
		host.entries["u"] shouldBe "pw"
	}

	test("has nothing to move, unshare or log for an account that can keep no configuration, as one without a home") {
		val home = tempdir().toPath().resolve("home")
		home.writeText("a file where the home directory should be")
		val migration = MigrateTsaCredentialKeysUseCase(
			FileConfigRepository(home.resolve("config.json")),
			lazy { error("The credential store was opened") },
		)

		val logged = loggedDuring {
			migration().shouldBeRight() shouldBe 0
			migration.unshare().shouldBeRight()
		}

		logged shouldBe emptyList()
	}

	test("gives the save's error and keeps every old entry when the configuration cannot be saved") {
		val config = AppConfig(global = GlobalConfig(timestampServer = server(tsa)))
		val host = Host(config, mutableMapOf("u" to "pw")).apply { saveFails = true }

		host.migrate().shouldBeLeft()

		host.config shouldBe config
		host.entries["u"] shouldBe "pw"
	}
})
