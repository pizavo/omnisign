package cz.pizavo.omnisign.di

import cz.pizavo.omnisign.auth.SESSIONS_DB_FILE_PROPERTY
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.getPosixFilePermissions
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.koin.core.Koin
import org.koin.dsl.koinApplication
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteConnection

/**
 * Verifies the session database the server's DI graph opens: the graph creates the database's
 * directory when it is missing, and stops with a message naming a directory it cannot create, rather
 * than leaving SQLite to report later that it cannot open the file. On Linux and macOS, it keeps the
 * database to the server's account. Its transactions take the write lock as they begin and wait for it.
 */
class ServerSessionsDatabaseBindingTest : FunSpec({

	val secrets = ServerSecrets(
		jwtSecret = null,
		tlsKeystorePassword = null,
		tlsPrivateKeyPassword = null,
		signingKeystorePassword = null,
		oidcClientSecrets = emptyMap(),
	)

	/**
	 * Point [SESSIONS_DB_FILE_PROPERTY] at [dbFile], start the graph the server installs at boot, hand
	 * it to [block], and close the graph and clear the property afterwards.
	 */
	fun withServerGraph(dbFile: File, block: (Koin) -> Unit) {
		val serverConfig = ServerConfig(
			listen = ListenConfig(host = "127.0.0.1"),
			cors = CorsConfig(allowedOrigins = listOf("*")),
		)
		System.setProperty(SESSIONS_DB_FILE_PROPERTY, dbFile.absolutePath)
		try {
			val application = koinApplication {
				modules(
					appModule,
					jvmRepositoryModule,
					serverModule(serverConfig, secrets, AppConfig(global = GlobalConfig())),
				)
			}
			try {
				block(application.koin)
			} finally {
				application.close()
			}
		} finally {
			System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
		}
	}

	test("opening the database creates its missing directory") {
		val dbFile = tempdir().resolve("home").resolve("omnisign").resolve("sessions.db")

		withServerGraph(dbFile) { koin -> koin.get<Database>() }

		dbFile.parentFile.isDirectory shouldBe true
	}

	test("on Linux and macOS, the database the graph opens is the server account's alone").config(
		enabledIf = { !System.getProperty("os.name").lowercase().contains("win") },
	) {
		val dbFile = tempdir().resolve("home").resolve("omnisign").resolve("sessions.db")

		withServerGraph(dbFile) { koin -> koin.get<Database>() }

		dbFile.toPath().getPosixFilePermissions() shouldBe PosixFilePermissions.fromString("rw-------")
	}

	test("the transactions of the graph's database take the write lock as they begin, and wait for it") {
		withServerGraph(tempdir().resolve("sessions.db")) { koin ->
			transaction(koin.get<Database>()) {
				val connection = connection.connection as SQLiteConnection

				connection.connectionConfig.transactionMode shouldBe SQLiteConfig.TransactionMode.IMMEDIATE
				connection.busyTimeout shouldBe 5_000
			}
		}
	}

	test("a directory that cannot be created stops the opening with a message naming it") {
		val directory = tempfile("home-", ".txt").resolve("omnisign")

		withServerGraph(directory.resolve("sessions.db")) { koin ->
			val failure = shouldThrowAny { koin.get<Database>() }

			generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" / ") shouldContain
				"Cannot create ${directory.path}, the directory of the sessions database"
		}
	}
})
