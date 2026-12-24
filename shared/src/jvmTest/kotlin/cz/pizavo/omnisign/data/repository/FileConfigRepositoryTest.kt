package cz.pizavo.omnisign.data.repository

import arrow.core.flatMap
import cz.pizavo.omnisign.data.denyLookingUp
import cz.pizavo.omnisign.data.denyReading
import cz.pizavo.omnisign.data.existenceUnknown
import cz.pizavo.omnisign.data.firstReadRefused
import cz.pizavo.omnisign.data.posixZipFileSystem
import cz.pizavo.omnisign.data.withoutAtomicMoves
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.createDirectories
import kotlin.io.path.createLinkPointingTo
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteIfExists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.inputStream
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.notExists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Verifies [FileConfigRepository] file-based persistence: creation of defaults, round-trip
 * save/load, reads that return what another program saved since the last one, the fallback for a
 * file that cannot be read to the last configuration read or to the defaults, the load error that
 * names such a file, the refusal to save over it, also when it is only out of reach for a moment, the
 * load error of a file that is missing and cannot be created, as while its folder is away, and the
 * defaults that operations run with then, the atomic replacement of the file on a save, the
 * details its errors give, the dispatcher the file access runs on, and the lock
 * [FileConfigRepository.setActiveProfile] holds from its read to its save.
 *
 * The lock test runs the repository's file access on a [StandardTestDispatcher] that shares the
 * test's scheduler, so the coroutines it starts take turns in a fixed order: a save started beside
 * [FileConfigRepository.setActiveProfile] would run between its read and its save if it let go of
 * the lock in between.
 *
 * The tests of a file this user may not read, or not even look up, deny that through an ACL on Windows
 * and through the POSIX permissions elsewhere, and do not run as root, whom the permissions do not
 * stop.
 *
 * The symbolic-link test runs only where the test can create a link, which Windows allows only to an
 * administrator or in developer mode.
 */
class FileConfigRepositoryTest : FunSpec({

	val tmpDir = tempdir()

	fun repoAt(name: String): FileConfigRepository {
		val path = Path.of(tmpDir.absolutePath, name, "config.json")
		return FileConfigRepository(configPath = path)
	}

	fun repoAtPath(path: Path): FileConfigRepository =
		FileConfigRepository(configPath = path)

	fun fileWith(name: String, text: String): Path {
		val path = Path.of(tmpDir.absolutePath, name, "config.json")
		path.parent.toFile().mkdirs()
		path.writeText(text)
		return path
	}

	fun unreadable(path: Path): LocalizableText =
		LocalizableText.of(MessageKey.CONFIG_UNREADABLE_NOT_OVERWRITTEN, path.toAbsolutePath().toString())

	/**
	 * The message of a load that finds the configuration file at [path] but cannot read or decode it.
	 */
	fun cannotBeRead(path: Path): LocalizableText =
		LocalizableText.of(MessageKey.CONFIG_UNREADABLE, path.toAbsolutePath().toString())

	/** The message of a load that finds no configuration file at [path] and cannot create it. */
	fun notCreated(path: Path): LocalizableText =
		LocalizableText.of(MessageKey.CONFIG_NOT_CREATED, path.toAbsolutePath().toString())

	/** The configuration file of a new folder named [name] that is away: a file stands in its place. */
	fun fileInFolderAway(name: String): Path {
		val folder = Path.of(tmpDir.absolutePath, name)
		folder.writeText("a file where the folder of the configuration should be")
		return folder.resolve("config.json")
	}

	fun canCreateSymbolicLinks(): Boolean {
		val probe = createTempDirectory("symlink-probe")
		return try {
			probe.resolve("link").createSymbolicLinkPointingTo(probe.resolve("target"))
			true
		} catch (_: Exception) {
			false
		} finally {
			probe.toFile().deleteRecursively()
		}
	}

	test("loadConfig creates default config when file does not exist") {
		val repo = repoAt("no-file")

		val config = repo.loadConfig().shouldBeRight()
		config shouldBe AppConfig(global = GlobalConfig())
	}

	test("loadConfig persists the default config to disk") {
		val path = Path.of(tmpDir.absolutePath, "persist-default", "config.json")
		val repo = repoAtPath(path)

		repo.loadConfig().shouldBeRight()
		path.toFile().exists() shouldBe true
	}

	test("round-trip save and load preserves config") {
		val repo = repoAt("round-trip")
		val config = AppConfig(
			global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512),
			profiles = mapOf("test" to ProfileConfig(name = "test")),
		)

		repo.saveConfig(config).shouldBeRight()
		val loaded = repo.loadConfig().shouldBeRight()

		loaded.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
		loaded.profiles.shouldContainKey("test")
	}

	test("loadConfig returns LoadFailed naming the file for corrupt JSON, and leaves the file as it was") {
		val path = fileWith("corrupt", "{{{invalid json")

		val repo = repoAtPath(path)
		val error = repo.loadConfig().shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.LoadFailed>()
		error.text shouldBe cannotBeRead(path)
		error.details shouldBe error.cause.shouldBeInstanceOf<SerializationException>().message
		path.readText() shouldBe "{{{invalid json"
	}

	test("getCurrentConfig returns the config the file holds") {
		val repo = repoAt("cached")
		val config = AppConfig(
			global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384),
		)
		repo.saveConfig(config).shouldBeRight()
		repo.loadConfig().shouldBeRight()

		val current = repo.getCurrentConfig()
		current.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
	}

	test("getCurrentConfig falls back to default when load fails") {
		val path = fileWith("fallback", "not valid json")

		val repo = repoAtPath(path)
		val current = repo.getCurrentConfig()
		current shouldBe AppConfig(global = GlobalConfig())
	}

	test("getCurrentConfig returns what another program saved since this repository last read the file") {
		val path = Path.of(tmpDir.absolutePath, "other-program", "config.json")
		val desktop = repoAtPath(path)
		desktop.saveConfig(AppConfig(global = GlobalConfig())).shouldBeRight()
		desktop.getCurrentConfig().profiles.keys shouldBe emptySet()

		repoAtPath(path).saveConfig(AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work")))).shouldBeRight()

		desktop.getCurrentConfig().profiles.keys shouldContainExactly setOf("work")
	}

	test("setActiveProfile keeps what another program saved since this repository last read the file") {
		val path = Path.of(tmpDir.absolutePath, "active-after-other", "config.json")
		val desktop = repoAtPath(path)
		desktop.saveConfig(AppConfig(global = GlobalConfig())).shouldBeRight()
		desktop.getCurrentConfig()
		repoAtPath(path).saveConfig(AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work")))).shouldBeRight()

		desktop.setActiveProfile("work").shouldBeRight()

		val saved = repoAtPath(path).loadConfig().shouldBeRight()
		saved.profiles.keys shouldContainExactly setOf("work")
		saved.activeProfile shouldBe "work"
	}

	test("setActiveProfile reads and saves under one hold of the lock, so a save started beside it comes after it, not between") {
		val path = Path.of(tmpDir.absolutePath, "active-under-lock", "config.json")
		runTest {
			val repo = FileConfigRepository(path, StandardTestDispatcher(testScheduler))
			repo.saveConfig(AppConfig(global = GlobalConfig())).shouldBeRight()

			val activation = launch { repo.setActiveProfile("work").shouldBeRight() }
			val save = launch {
				repo.saveConfig(AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work")))).shouldBeRight()
			}
			activation.join()
			save.join()
		}

		repoAtPath(path).loadConfig().shouldBeRight().profiles.keys shouldContainExactly setOf("work")
	}

	test("a config file that turns invalid after a save keeps serving the config saved, and a save over it is refused") {
		val path = Path.of(tmpDir.absolutePath, "invalid-after-save", "config.json")
		val repo = repoAtPath(path)
		val config = AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384))
		repo.saveConfig(config).shouldBeRight()

		path.writeText("not valid json")

		repo.getCurrentConfig() shouldBe config
		repo.loadConfig().shouldBeLeft().shouldBeInstanceOf<ConfigurationError.LoadFailed>().text shouldBe cannotBeRead(path)
		repo.saveConfig(config).shouldBeLeft().shouldBeInstanceOf<ConfigurationError.SaveFailed>().text shouldBe
			unreadable(path)
		path.readText() shouldBe "not valid json"
	}

	test("a config file that turns invalid after a read keeps serving the config read, not the one saved before it") {
		val path = Path.of(tmpDir.absolutePath, "invalid-after-read", "config.json")
		val repo = repoAtPath(path)
		repo.saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384))).shouldBeRight()
		val other = AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work")))
		repoAtPath(path).saveConfig(other).shouldBeRight()
		repo.getCurrentConfig() shouldBe other

		path.writeText("not valid json")

		repo.getCurrentConfig() shouldBe other
	}

	test("a config file deleted after a read is not brought back from memory: the next read starts over from the defaults") {
		val path = Path.of(tmpDir.absolutePath, "deleted", "config.json")
		val repo = repoAtPath(path)
		repo.saveConfig(AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work")))).shouldBeRight()
		repo.getCurrentConfig().profiles.keys shouldContainExactly setOf("work")

		path.deleteIfExists()

		repo.getCurrentConfig() shouldBe AppConfig(global = GlobalConfig())
		repoAtPath(path).loadConfig().shouldBeRight() shouldBe AppConfig(global = GlobalConfig())
	}

	test("a change built on the defaults of a config written by a newer build leaves its profiles in the file") {
		val text = """{"global": {"defaultHashAlgorithm": "SHA3_1024"}, "profiles": {"work": {"name": "work"}}}"""
		val path = fileWith("newer-build", text)
		val repo = repoAtPath(path)

		val current = repo.getCurrentConfig()
		current shouldBe AppConfig(global = GlobalConfig())
		val changed = current.copy(global = current.global.copy(defaultHashAlgorithm = HashAlgorithm.SHA512))
		val error = repo.saveConfig(changed).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
		error.text shouldBe unreadable(path)
		path.readText() shouldBe text
	}

	test("saveConfig refuses to replace a config file left invalid by a hand edit") {
		val text = """{"global": {"defaultHashAlgorithm": "SHA512",}}"""
		val path = fileWith("trailing-comma", text)

		val error = repoAtPath(path).saveConfig(AppConfig(global = GlobalConfig())).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
		error.text shouldBe unreadable(path)
		error.details shouldBe error.cause.shouldBeInstanceOf<SerializationException>().message
		path.readText() shouldBe text
	}

	test("the error for a config file that does not decode says where, in words that quote nothing of the file") {
		val url = "https://user:secret@host/path?key=token#x"
		mapOf(
			"""{"global": {"timestampServer": {"url": "$url", "timeout": "soon"}}}""" to
				"The value of global.timestampServer.timeout at line 1, column ",
			"""{"global": {"timestampServer": "$url"}}""" to
				"The value of global.timestampServer at line 1, column ",
			"""{"global": {"timestampServer": {"url": "$url"""" to
				"The document is not valid JSON at line 1, column ",
		).entries.forEachIndexed { index, (text, reason) ->
			withClue(text) {
				val error = repoAtPath(fileWith("quoted-$index", text)).loadConfig().shouldBeLeft()

				error.shouldBeInstanceOf<ConfigurationError.LoadFailed>()
				error.details.shouldNotBeNull() shouldContain reason
				val shown = error.details + error.cause?.stackTraceToString()
				listOf("secret", "key=", "user:", "#x", "soon").forEach { shown shouldNotContain it }
			}
		}
	}

	test("a URL where a setting takes a name is hidden in the errors of a load and a save, which name the setting") {
		val url = "https://user:secret@host/path?key=token#x"
		val repository = repoAtPath(fileWith("url-for-a-name", """{"global": {"defaultHashAlgorithm": "$url"}}"""))

		listOf(
			repository.loadConfig().shouldBeLeft().shouldBeInstanceOf<ConfigurationError.LoadFailed>(),
			repository.saveConfig(AppConfig(global = GlobalConfig())).shouldBeLeft()
				.shouldBeInstanceOf<ConfigurationError.SaveFailed>(),
		).forEach { error ->
			error.details.shouldNotBeNull() shouldContain "The value of global.defaultHashAlgorithm is not of the kind"
			val cause = error.cause.shouldBeInstanceOf<SerializationException>()
			cause.message shouldBe error.details
			listOf("secret", "token", "user:", "#x").forEach { cause.stackTraceToString() shouldNotContain it }
		}
	}

	test("a config file this user may not read fails to load and is not replaced, the error naming the denied access").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val path = Path.of(tmpDir.absolutePath, "read-denied", "config.json")
		val repo = repoAtPath(path)
		repo.saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384))).shouldBeRight()
		val restore = denyReading(path)

		try {
			val loadError = repo.loadConfig().shouldBeLeft()
			loadError.shouldBeInstanceOf<ConfigurationError.LoadFailed>()
			loadError.text shouldBe cannotBeRead(path)
			loadError.cause.shouldBeInstanceOf<AccessDeniedException>()
			loadError.details shouldBe "AccessDeniedException"

			val saveError = repo.saveConfig(AppConfig(global = GlobalConfig())).shouldBeLeft()
			saveError.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
			saveError.text shouldBe unreadable(path)
			saveError.cause.shouldBeInstanceOf<AccessDeniedException>()
			saveError.details shouldBe "AccessDeniedException"
		} finally {
			restore()
		}
		repoAtPath(path).loadConfig().shouldBeRight().global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
	}

	test("a config file that cannot be looked up is not missing: no defaults are read or saved in its place").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val path = Path.of(tmpDir.absolutePath, "look-up-denied", "config.json")
		val stored = AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work")))
		repoAtPath(path).saveConfig(stored).shouldBeRight()
		val repo = repoAtPath(path)
		val restore = denyLookingUp(path)

		try {
			repo.loadConfig().shouldBeLeft().shouldBeInstanceOf<ConfigurationError.LoadFailed>().text shouldBe
				cannotBeRead(path)
			repo.getCurrentConfig() shouldBe AppConfig()
			repo.saveConfig(AppConfig()).shouldBeLeft().shouldBeInstanceOf<ConfigurationError.SaveFailed>().text shouldBe
				unreadable(path)
			repo.setActiveProfile("work").shouldBeLeft().shouldBeInstanceOf<ConfigurationError.LoadFailed>()
				.text shouldBe cannotBeRead(path)
		} finally {
			restore()
		}
		repoAtPath(path).loadConfig().shouldBeRight() shouldBe stored
	}

	test("no caller gets the defaults to change while the config folder is away, nor saves them once it is back") {
		val path = fileInFolderAway("folder-away")
		val repo = repoAtPath(path)
		/** Add the profile named [name] to the configuration a load answers with, as each use case does. */
		suspend fun addProfile(name: String) = repo.loadConfig().flatMap {
			repo.saveConfig(it.copy(profiles = it.profiles + (name to ProfileConfig(name = name))))
		}

		for (error in listOf(addProfile("one"), repo.setActiveProfile("one")).map { it.shouldBeLeft() }) {
			error.shouldBeInstanceOf<ConfigurationError.LoadFailed>().text shouldBe notCreated(path)
			error.details shouldBe error.cause.shouldNotBeNull()::class.simpleName
		}
		repo.getCurrentConfig() shouldBe AppConfig()

		path.parent.deleteIfExists()
		val stored = AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work")))
		repoAtPath(path).saveConfig(stored).shouldBeRight()
		repo.getCurrentConfig() shouldBe stored
		addProfile("one").shouldBeRight()
		repoAtPath(path).loadConfig().shouldBeRight().profiles.keys shouldContainExactly setOf("work", "one")
	}

	test("operations go on with the configuration read last while the config folder is away") {
		val path = Path.of(tmpDir.absolutePath, "folder-gone", "config.json")
		val stored = AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work")))
		val repo = repoAtPath(path)
		repo.saveConfig(stored).shouldBeRight()

		path.deleteIfExists()
		path.parent.deleteIfExists()
		fileInFolderAway("folder-gone")

		repo.getCurrentConfig() shouldBe stored
		repo.loadConfig().shouldBeLeft().shouldBeInstanceOf<ConfigurationError.LoadFailed>().text shouldBe
			notCreated(path)
	}

	test("a config file that appears just as the defaults are about to be written is read, not replaced") {
		val stored = AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work")))
		val path = Path.of(tmpDir.absolutePath, "appears", "config.json")
		repoAtPath(path).saveConfig(stored).shouldBeRight()
		val before = path.readText()

		mockkStatic("java.nio.file.Files")
		try {
			var asked = 0
			every { path.notExists() } answers { if (++asked == 1) true else callOriginal() }
			repoAtPath(path).loadConfig().shouldBeRight() shouldBe stored
			asked shouldBeGreaterThan 1
		} finally {
			unmockkStatic("java.nio.file.Files")
		}

		path.readText() shouldBe before
		path.parent.listDirectoryEntries().map { it.name } shouldContainExactly listOf("config.json")
	}

	test("setActiveProfile saves nothing when its read is refused, though the file could be read for the save") {
		val path = Path.of(tmpDir.absolutePath, "active-refused-once", "config.json")
		repoAtPath(path).saveConfig(AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work")))).shouldBeRight()
		val before = path.readText()
		val repo = repoAtPath(path)

		val error = firstReadRefused(path) { repo.setActiveProfile("work") }.shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.LoadFailed>()
		error.text shouldBe cannotBeRead(path)
		error.details shouldBe "FileSystemException"
		error.cause.shouldBeInstanceOf<FileSystemException>()
		path.readText() shouldBe before
	}

	test("setActiveProfile leaves a config file it cannot read as it was") {
		val path = fileWith("active-profile", "not valid json")

		val error = repoAtPath(path).setActiveProfile("work").shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.LoadFailed>()
		error.text shouldBe cannotBeRead(path)
		path.readText() shouldBe "not valid json"
	}

	test("once the unreadable file is moved away, the next save starts over from the config it is given") {
		val path = fileWith("moved-away", "not valid json")
		val repo = repoAtPath(path)
		repo.saveConfig(AppConfig(global = GlobalConfig())).shouldBeLeft()

		path.moveTo(path.resolveSibling("config.json.broken"))
		repo.saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384))).shouldBeRight()

		repoAtPath(path).loadConfig().shouldBeRight().global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
	}

	test("a save replaces the config file instead of rewriting it in place, so a cut-short save cannot truncate it") {
		val path = Path.of(tmpDir.absolutePath, "replace", "config.json")
		val repo = repoAtPath(path)
		repo.saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384))).shouldBeRight()
		val before = path.readText()
		val previous = path.resolveSibling("previous.json")
		previous.createLinkPointingTo(path)

		repo.saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512))).shouldBeRight()

		previous.readText() shouldBe before
		repoAtPath(path).loadConfig().shouldBeRight().global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
	}

	test("where the file system moves no file atomically, a save replaces the config file all the same") {
		val path = Path.of(tmpDir.absolutePath, "no-atomic-move", "config.json")
		val repo = repoAtPath(path)
		repo.saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384))).shouldBeRight()

		withoutAtomicMoves {
			repo.saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512)))
		}.shouldBeRight()

		repoAtPath(path).loadConfig().shouldBeRight().global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
		path.parent.listDirectoryEntries().map { it.name } shouldContainExactly listOf("config.json")
	}

	test("a save through a symbolic link replaces the file it leads to and keeps the link").config(
		enabledIf = { canCreateSymbolicLinks() },
	) {
		val real = Path.of(tmpDir.absolutePath, "dotfiles", "omnisign.json")
		repoAtPath(real).saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384)))
			.shouldBeRight()
		val link = Path.of(tmpDir.absolutePath, "linked", "config.json")
		link.parent.createDirectories()
		link.createSymbolicLinkPointingTo(real)

		repoAtPath(link).saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512)))
			.shouldBeRight()

		link.isSymbolicLink() shouldBe true
		repoAtPath(real).loadConfig().shouldBeRight().global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
		real.parent.listDirectoryEntries().map { it.name } shouldContainExactly listOf("omnisign.json")
	}

	test("a save follows a chain of relative symbolic links to the file at its end, which may not exist yet").config(
		enabledIf = { canCreateSymbolicLinks() },
	) {
		val root = Path.of(tmpDir.absolutePath, "chain")
		val real = root.resolve("store").resolve("omnisign.json")
		real.parent.createDirectories()
		val middle = root.resolve("middle.json")
		middle.createSymbolicLinkPointingTo(Path.of("store", "omnisign.json"))
		val link = root.resolve("app").resolve("config.json")
		link.parent.createDirectories()
		link.createSymbolicLinkPointingTo(Path.of("..", "middle.json"))

		repoAtPath(link).saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512)))
			.shouldBeRight()

		link.isSymbolicLink() shouldBe true
		middle.isSymbolicLink() shouldBe true
		repoAtPath(real).loadConfig().shouldBeRight().global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
	}

	test("a save leaves no temporary file beside the config file") {
		val path = Path.of(tmpDir.absolutePath, "no-temp", "config.json")
		val repo = repoAtPath(path)
		repo.loadConfig().shouldBeRight()

		repo.saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512))).shouldBeRight()

		path.parent.listDirectoryEntries().map { it.name } shouldContainExactly listOf("config.json")
	}

	test("a config file that starts with a byte order mark loads, and a save replaces it") {
		val text = """{"global": {"defaultHashAlgorithm": "SHA512"}, "profiles": {"work": {"name": "work"}}}"""
		val path = fileWith("byte-order-mark", "\uFEFF$text")
		val repo = repoAtPath(path)

		repo.loadConfig().shouldBeRight().profiles.shouldContainKey("work")
		repo.setActiveProfile("work").shouldBeRight()

		val reloaded = repoAtPath(path).loadConfig().shouldBeRight()
		reloaded.activeProfile shouldBe "work"
		reloaded.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
	}

	test("a save waits for another program to let go of the config file, which Windows does not atomically replace while it is open").config(
		enabledIf = { System.getProperty("os.name").lowercase().contains("win") },
	) {
		val path = Path.of(tmpDir.absolutePath, "held-open", "config.json")
		val repo = repoAtPath(path)
		repo.saveConfig(AppConfig(global = GlobalConfig())).shouldBeRight()
		val reader = path.inputStream()
		val probe = path.resolveSibling("probe.json")
		probe.writeText("{}")
		shouldThrow<FileSystemException> { probe.moveTo(path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
		probe.deleteIfExists()

		val save = async(Dispatchers.IO) {
			repo.saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512)))
		}
		delay(100)
		reader.close()

		save.await().shouldBeRight()
		repoAtPath(path).loadConfig().shouldBeRight().global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
	}

	test("a save that cannot replace a config file another program keeps open fails, leaving it and no temporary file").config(
		enabledIf = { System.getProperty("os.name").lowercase().contains("win") },
	) {
		val path = Path.of(tmpDir.absolutePath, "held-for-good", "config.json")
		val repo = repoAtPath(path)
		repo.saveConfig(AppConfig(global = GlobalConfig())).shouldBeRight()
		val before = path.readText()

		val error = path.inputStream().use {
			repo.saveConfig(AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512))).shouldBeLeft()
		}

		error.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.CONFIG_SAVE_FAILED)
		val cause = error.cause.shouldBeInstanceOf<FileSystemException>()
		error.details shouldBe cause::class.simpleName
		path.readText() shouldBe before
		path.parent.listDirectoryEntries().map { it.name } shouldContainExactly listOf("config.json")
	}

	test("saveConfig refuses to replace a read-only config file") {
		val path = Path.of(tmpDir.absolutePath, "readonly", "config.json")
		val repo = repoAtPath(path)
		repo.saveConfig(AppConfig(global = GlobalConfig())).shouldBeRight()
		val before = path.readText()
		path.toFile().setReadOnly()

		try {
			val error = repo.saveConfig(
				AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512)),
			).shouldBeLeft()

			error.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
			error.text shouldBe LocalizableText.of(MessageKey.CONFIG_READ_ONLY, path.toAbsolutePath().toString())
			path.readText() shouldBe before
		} finally {
			path.toFile().setWritable(true)
		}
	}

	test("saveConfig returns SaveFailed when the config directory cannot be created") {
		val blocker = Path.of(tmpDir.absolutePath, "blocker")
		blocker.writeText("a file where the config directory should be")

		val error = repoAtPath(blocker.resolve("config.json")).saveConfig(AppConfig(global = GlobalConfig()))
			.shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.CONFIG_SAVE_FAILED)
	}

	test("a config file whose directory would have to be a file is missing, and cannot be created") {
		val path = fileInFolderAway("home-is-a-file").resolveSibling(".config").resolve("config.json")

		for (error in listOf(repoAtPath(path).loadConfig(), existenceUnknown(path) { repoAtPath(path).loadConfig() })) {
			error.shouldBeLeft().shouldBeInstanceOf<ConfigurationError.LoadFailed>().text shouldBe notCreated(path)
		}
		existenceUnknown(path) { repoAtPath(path).getCurrentConfig() } shouldBe AppConfig()
	}

	test("a config file that cannot be told missing, as on a share that is offline, fails to load") {
		val path = Path.of(tmpDir.absolutePath, "offline-share", "config.json")

		existenceUnknown(path) { repoAtPath(path).loadConfig() }.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.LoadFailed>().text shouldBe cannotBeRead(path)
	}

	test("the file access runs on the dispatcher the repository was given") {
		val dispatches = AtomicInteger(0)
		val io = object : CoroutineDispatcher() {
			override fun dispatch(context: CoroutineContext, block: Runnable) {
				dispatches.incrementAndGet()
				Dispatchers.IO.dispatch(context, block)
			}
		}
		val repo = FileConfigRepository(Path.of(tmpDir.absolutePath, "dispatcher", "config.json"), io)

		repo.loadConfig().shouldBeRight()
		val afterLoad = dispatches.get()
		repo.saveConfig(AppConfig(global = GlobalConfig())).shouldBeRight()
		val afterSave = dispatches.get()
		repo.getCurrentConfig()
		val afterRead = dispatches.get()
		repo.setActiveProfile(null).shouldBeRight()

		afterLoad shouldBeGreaterThan 0
		afterSave shouldBeGreaterThan afterLoad
		afterRead shouldBeGreaterThan afterSave
		dispatches.get() shouldBeGreaterThan afterRead
	}

	test("the config file is its owner's alone where the file system keeps POSIX permissions") {
		posixZipFileSystem(tmpDir.toPath().resolve("posix.zip")).use { fs ->
			val path = fs.getPath("/omnisign/config.json")

			repoAtPath(path).saveConfig(AppConfig(global = GlobalConfig())).shouldBeRight()

			path.getPosixFilePermissions() shouldBe
				setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
		}
	}

	test("saveConfig sets POSIX owner-only permissions on non-Windows").config(
		enabledIf = { !System.getProperty("os.name").lowercase().contains("win") },
	) {
		val repo = repoAt("posix-perms")
		repo.saveConfig(AppConfig(global = GlobalConfig())).shouldBeRight()

		val path = Path.of(tmpDir.absolutePath, "posix-perms", "config.json")
		val perms = path.getPosixFilePermissions()
		perms.toList().shouldContainExactlyInAnyOrder(
			PosixFilePermission.OWNER_READ,
			PosixFilePermission.OWNER_WRITE,
		)
	}

	test("loadConfig sets POSIX owner-only permissions when creating default config on non-Windows").config(
		enabledIf = { !System.getProperty("os.name").lowercase().contains("win") },
	) {
		val path = Path.of(tmpDir.absolutePath, "posix-default", "config.json")
		val repo = repoAtPath(path)
		repo.loadConfig().shouldBeRight()

		val perms = path.getPosixFilePermissions()
		perms.toList().shouldContainExactlyInAnyOrder(
			PosixFilePermission.OWNER_READ,
			PosixFilePermission.OWNER_WRITE,
		)
	}
})
