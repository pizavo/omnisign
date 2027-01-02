package cz.pizavo.omnisign.data.repository

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.file.InterProcessLock
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.div
import kotlin.io.path.readBytes
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/**
 * Verifies [SettingsLock]: that it orders the changes of this process and waits for those of another one, for a
 * limited time, that it lets go of the lock however a change ends, that a change inside a change fails instead of
 * waiting for itself, and that a folder whose files cannot be locked does not stop a change.
 *
 * A second [InterProcessLock] on the file stands for another process, which the JVM refuses it as the operating
 * system would. One test starts a JVM that holds the lock for real. It does not run on Windows, where a spec would
 * open a console window with it.
 */
class SettingsLockTest : FunSpec({

	timeout = 2.minutes.inWholeMilliseconds

	/** The path of a lock file in a new directory. */
	fun newLockFile(): Path = tempdir().toPath() / "settings.lock"

	/** What another process would lock to keep [file]'s settings to itself. */
	fun otherProcess(file: Path) = InterProcessLock(file, "settings")

	/** Run [block] while another JVM holds the lock on [lockFile], and wait until that JVM has exited. */
	suspend fun whileAnotherProcessHolds(lockFile: Path, block: suspend () -> Unit) {
		val holder = ProcessBuilder(
			(Path(System.getProperty("java.home")) / "bin" / "java").toString(),
			"-cp",
			System.getProperty("java.class.path"),
			"cz.pizavo.omnisign.data.repository.SettingsLockHolderKt",
			lockFile.toString(),
		).redirectErrorStream(true).start()
		try {
			holder.inputReader().lineSequence().contains(SETTINGS_LOCK_HELD).shouldBeTrue()
			block()
		} finally {
			holder.outputStream.close()
			holder.waitFor()
		}
	}

	test("a change runs under the lock, returns what it made, and releases the lock") {
		val file = newLockFile()

		SettingsLock(file).withLock {
			otherProcess(file).tryAcquire().shouldBeNull()
			"made".right()
		}.shouldBeRight() shouldBe "made"

		otherProcess(file).tryAcquire().shouldNotBeNull().close()
	}

	test("a second change of this process waits until the first one is done") {
		val lock = SettingsLock(newLockFile())
		val steps = mutableListOf<String>()
		val started = CompletableDeferred<Unit>()
		val finish = CompletableDeferred<Unit>()
		val first = async {
			lock.withLock {
				started.complete(Unit)
				finish.await()
				steps += "first"
				Unit.right()
			}
		}
		started.await()
		val second = async {
			lock.withLock {
				steps += "second"
				Unit.right()
			}
		}
		repeat(10) { yield() }
		steps shouldBe emptyList()

		finish.complete(Unit)

		first.await().shouldBeRight()
		second.await().shouldBeRight()
		steps shouldBe listOf("first", "second")
	}

	test("a change is refused without being made while another process keeps the lock, and made once it let go") {
		val file = newLockFile()
		val lock = SettingsLock(InterProcessLock(file, "settings", attempts = 3))
		var made = 0
		/** Count this change. */
		fun change(): OperationResult<Int> = (++made).right()

		otherProcess(file).tryAcquire().shouldNotBeNull().use {
			val (refused, waited) = measureTimedValue { lock.withLock { change() } }

			val error = refused.shouldBeLeft().shouldBeInstanceOf<ConfigurationError.SaveFailed>()
			error.text shouldBe LocalizableText.of(MessageKey.CONFIG_BUSY)
			error.details shouldBe file.toAbsolutePath().toString()
			waited shouldBeGreaterThanOrEqualTo 90.milliseconds
			made shouldBe 0
		}

		lock.withLock { change() }.shouldBeRight() shouldBe 1
	}

	test("the lock is released after a change that returned an error and after one that threw") {
		val file = newLockFile()
		val lock = SettingsLock(file)
		val refusal = ConfigurationError.profileNotFound("work")

		lock.withLock { refusal.left() }.shouldBeLeft() shouldBe refusal
		otherProcess(file).tryAcquire().shouldNotBeNull().close()
		shouldThrow<IOException> { lock.withLock<Unit> { throw IOException("a fault in the change") } }
		otherProcess(file).tryAcquire().shouldNotBeNull().close()

		lock.withLock { Unit.right() }.shouldBeRight()
	}

	test("a change inside a change of the same settings throws at once, and one of other settings is made") {
		val lock = SettingsLock(newLockFile())
		val others = SettingsLock(newLockFile())

		withTimeout(5.seconds) {
			shouldThrow<IllegalStateException> {
				lock.withLock { lock.withLock { Unit.right() } }
			}.message shouldContain "from within a change of the settings"
			lock.withLock { others.withLock { "other settings".right() } }.shouldBeRight() shouldBe "other settings"
		}
	}

	test("the folder of the lock file is created, so that the first change of all is locked too") {
		val file = tempdir().toPath() / "config" / "omnisign" / "settings.lock"

		SettingsLock(file).withLock {
			otherProcess(file).tryAcquire().shouldBeNull()
			Unit.right()
		}.shouldBeRight()
	}

	test("a change is made without the lock where the file cannot be locked") {
		val unlockable =
			InterProcessLock(newLockFile(), "settings", openLockFile = { throw IOException("no locks here") })

		SettingsLock(unlockable).withLock { "made".right() }.shouldBeRight() shouldBe "made"
	}

	test("a change of the configuration fails while another process keeps the lock, and works once it has exited")
		.config(enabledIf = { !System.getProperty("os.name").startsWith("Windows") }) {
			val folder = tempdir().toPath()
			val configFile = folder / "config.json"
			val lockFile = folder / "settings.lock"
			val repository = FileConfigRepository(
				configFile,
				settingsLock = SettingsLock(InterProcessLock(lockFile, "settings", attempts = 3)),
			)
			repository.loadConfig().shouldBeRight()
			val before = configFile.readBytes().toList()
			/** Add a profile to the configuration, as the use cases do. */
			suspend fun addProfile() = repository.changeConfig {
				it.copy(profiles = it.profiles + ("work" to ProfileConfig(name = "work"))).right()
			}

			whileAnotherProcessHolds(lockFile) {
				addProfile().shouldBeLeft() shouldBe ConfigurationError.busy(lockFile.toAbsolutePath().toString())
				configFile.readBytes().toList() shouldBe before
				repository.loadConfig().shouldBeRight() shouldBe AppConfig()
			}

			addProfile().shouldBeRight().profiles.containsKey("work").shouldBeTrue()
			(configFile.readBytes().toList() == before).shouldBeFalse()
		}
})
