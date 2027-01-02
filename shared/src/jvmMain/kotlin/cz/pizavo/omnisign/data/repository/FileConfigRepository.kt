package cz.pizavo.omnisign.data.repository

import arrow.core.flatMap
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.file.moveOver
import cz.pizavo.omnisign.data.file.moveOverRetrying
import cz.pizavo.omnisign.data.serializer.decodeDocument
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.withoutPolicyUpdateDates
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.isWritable
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.notExists
import kotlin.io.path.readSymbolicLink
import kotlin.io.path.setPosixFilePermissions

/**
 * JVM implementation of ConfigRepository using JSON files.
 *
 * The CLI, the desktop app and the scheduled renewal share the file, so every read, by
 * [getCurrentConfig] as much as by [loadConfig], reads it again: a change another process saved
 * reaches the next read instead of being hidden by an older copy.
 *
 * [changeConfig], and with it [setActiveProfile], holds the [SettingsLock] from its read to its save,
 * which keeps out every other change, of this process and of the others, so a change is always built
 * on the one before it. When another process keeps the lock for too long, the change fails with
 * [ConfigurationError.busy] and the file stays as it is. Where the file cannot be locked at all, as
 * on a network share without locks, the change is made all the same, and two processes that save in
 * the same instant can then still undo each other's change, as can a hand edit or a version of
 * OmniSign from before the lock, which do not know of it.
 *
 * A read takes no lock and creates no lock file, so that it works in a folder nobody may write to.
 * It does not need one: every write replaces the file atomically through a temporary file in the same
 * directory, so a reader in any process sees the previous configuration or the new one, never a
 * half-written file, and a crash or a full disk during a save leaves the previous file in place. A
 * [Mutex] orders the reads and writes of this instance among themselves, each on its own, so that a
 * change can read the configuration while it is being made.
 * A configuration file that is a symbolic link stays one: the save replaces the file it leads to.
 * Windows refuses an atomic replace of a file that another program holds open, so a refused
 * replace is tried again for a moment before the save fails. As the temporary file is created
 * beside the file it replaces, a save needs write access to that directory, not only to the file.
 *
 * A configuration file that exists but cannot be decoded — a hand edit left it invalid, a write by
 * an older build was cut short, or a newer build wrote a value this one does not know — is never
 * replaced: a change fails instead, because the file may hold profiles, renewal jobs and settings
 * that the configuration being saved lacks. That holds for a file that turned so between the read and
 * the save too. The user fixes the file or moves it away, and the next change works.
 *
 * A setting this version does not know, as a newer one wrote it, is not part of the configuration
 * that a read answers with, so an export does not hold it, but a save keeps it in the file for as
 * long as the block it belongs to is there ([withUnknownSettingsOf]): an older version used beside a
 * newer one, or for a while in its place, does not cost the user its settings.
 *
 * A policy update date that an earlier version stored with the algorithm settings is not part of that
 * configuration either ([withoutPolicyUpdateDates]), and a save does not keep it, as this version knows it.
 *
 * That refusal does not make the fallback of [getCurrentConfig] safe to build a change on. A file
 * may be out of reach for a moment only, as while another program holds it or while the network
 * folder it is in is away, and be readable again when the change is saved; the fallback, an older
 * configuration or the defaults, would then replace what the file holds. So [changeConfig] reads as
 * [loadConfig] does, and fails with the read. A file counts as
 * missing only when the file system says that there is none, not when it cannot tell, and [loadConfig]
 * answers with the defaults only once it has created the missing file with them. Where it cannot, as
 * while the folder of the file is away, it fails as well, so that no change is built on the defaults
 * and saved over the file once the folder is back. An account that has no home directory, or may not
 * write to its own, still runs its operations with the defaults, as [getCurrentConfig] does not fail.
 *
 * An error that an exception caused carries that exception as its cause. For an I/O failure its
 * details give the exception's class, since the message often holds only the path, as for a file
 * this user may not read or a replace that Windows refused; for any other failure, such as a file
 * that does not decode, they give the message. That message names the place and the setting, but
 * repeats nothing of the file ([decodeDocument]), whose URLs may hold credentials, as it also ends in
 * the log of a scheduled renewal.
 *
 * All file access runs on [ioDispatcher], and so does the change a caller of [changeConfig] makes, so
 * the repository is safe to call from a UI thread.
 *
 * @param configPath The configuration file.
 * @param ioDispatcher The dispatcher the file access runs on.
 * @param settingsLock The lock every change holds. A process has a single one for the folder, which the
 *   DI graph gives it.
 */
class FileConfigRepository(
    private val configPath: Path = getDefaultConfigPath(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val settingsLock: SettingsLock = SettingsLock(configPath.resolveSibling(SETTINGS_LOCK_FILE)),
) : ConfigRepository {

    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        exceptionsWithDebugInfo = false
    }

    /** Writes the settings that have their default too, which tells them from those this version does not know. */
    private val everySetting = Json(json) { encodeDefaults = true }

    private val mutex = Mutex()

    /**
     * The configuration this repository last read from the file or saved to it, which a read that
     * fails falls back to. Read and written only while [mutex] is held.
     */
    private var lastLoaded: AppConfig? = null

    /**
     * Load the configuration from the file, creating the file with the defaults when it does not
     * exist yet. When it cannot be created, the error, [ConfigurationError.notCreated], names it and
     * says why. A file that cannot be read or decoded, or of which the file system cannot tell whether
     * it exists, is left as it is, and the error, [ConfigurationError.unreadable], names it, so the
     * user knows which file to fix or move away.
     */
    override suspend fun loadConfig(): OperationResult<AppConfig> = withContext(ioDispatcher) {
        mutex.withLock { loadLocked() }
    }

    /**
     * [loadConfig] for a caller that already holds [mutex].
     */
    private fun loadLocked(): OperationResult<AppConfig> = if (isMissing()) createDefaults() else readFile()

    /** The configuration the file holds, or why it cannot be read or decoded. */
    private fun readFile(): OperationResult<AppConfig> =
        try {
            decodeFile().also { lastLoaded = it }.right()
        } catch (e: Exception) {
            ConfigurationError.unreadable(
                path = configPath.toAbsolutePath().toString(),
                details = e.failureDetails(),
                cause = e,
            ).left()
        }

    /**
     * Create the missing file with the defaults and answer with them, or with the reason it cannot be
     * created. It never replaces a file: one that is there by now, as when its folder came back or
     * another process created it, is read instead.
     */
    private fun createDefaults(): OperationResult<AppConfig> {
        val defaults = AppConfig(global = GlobalConfig())
        return try {
            writeAtomically(json.encodeToString(defaults).encodeToByteArray()) { new, target -> new.moveTo(target) }
            lastLoaded = defaults
            defaults.right()
        } catch (e: Exception) {
            if (!isMissing()) return readFile()
            ConfigurationError.notCreated(
                path = configPath.toAbsolutePath().toString(),
                details = e.failureDetails(),
                cause = e,
            ).left()
        }
    }

    /**
     * Make a change while holding [settingsLock], from the read of the file to the save, so that no
     * other change comes between them. Fails like [loadConfig] when the file cannot be read or created,
     * leaving it as it is, also when it can be read again a moment later.
     */
    override suspend fun changeConfig(
        change: suspend (AppConfig) -> OperationResult<AppConfig>,
    ): OperationResult<AppConfig> = withContext(ioDispatcher) {
        settingsLock.withLock {
            loadConfig().flatMap { change(it) }.flatMap { changed ->
                mutex.withLock { save(changed) }.map { changed }
            }
        }
    }

    /**
     * Save [config] over the configuration file, unless the file exists and cannot be read or
     * decoded, or is read-only: either way the file is left as it is and an error says why. What the
     * file holds that this version does not know is kept. The caller holds [mutex].
     */
    private fun save(config: AppConfig): OperationResult<Unit> {
        val document = if (isMissing()) {
            json.encodeToJsonElement(config).jsonObject
        } else {
            val merged = try {
                withUnknownSettings(config)
            } catch (e: Exception) {
                return ConfigurationError.unreadableNotOverwritten(
                    path = configPath.toAbsolutePath().toString(),
                    details = e.failureDetails(),
                    cause = e,
                ).left()
            }
            if (!configPath.isWritable()) {
                return ConfigurationError.readOnly(configPath.toAbsolutePath().toString()).left()
            }
            merged
        }
        return try {
            writeAtomically(json.encodeToString(document).encodeToByteArray())
            lastLoaded = config
            Unit.right()
        } catch (e: Exception) {
            ConfigurationError.saveFailed(details = e.failureDetails(), cause = e).left()
        }
    }

    /**
     * Whether there is certainly no configuration file: the file system says so, or a file stands
     * where one of the directories that lead to it would, as for an account whose home directory is
     * `/dev/null`, which Linux and macOS report as another failure than a missing file.
     */
    private fun isMissing(): Boolean =
        configPath.notExists() ||
            generateSequence(configPath.toAbsolutePath().parent) { it.parent }.any { it.exists() && !it.isDirectory() }

    /** The configuration the file holds now. The exception for a file that does not decode repeats nothing of it. */
    private fun decodeFile(): AppConfig = decode(configPath.readConfigText())

    /** The configuration [text], the text of the configuration file, holds, without any policy update date. */
    private fun decode(text: String): AppConfig =
        json.decodeDocument(AppConfig.serializer(), text).withoutPolicyUpdateDates()

    /**
     * What a save of [config] writes over the file: its settings, and those of the file that this
     * version does not know. Throws what [decodeFile] throws when the file cannot be read or decoded.
     */
    private fun withUnknownSettings(config: AppConfig): JsonObject {
        val text = configPath.readConfigText()
        return json.encodeToJsonElement(config).jsonObject.withUnknownSettingsOf(
            stored = json.decodeDocument(JsonObject.serializer(), text),
            read = everySettingOf(decode(text)),
            saved = everySettingOf(config),
        )
    }

    /**
     * Every setting of [config], also one that has its default. The validation section of a profile is
     * there even when it is `null`: a profile that is saved while nothing is left in that section loses
     * it, though nobody removed it, and an empty one means the same.
     */
    private fun everySettingOf(config: AppConfig): JsonObject {
        val profiles = config.profiles.mapValues { (_, profile) ->
            profile.copy(validation = profile.validation ?: ValidationConfig())
        }
        return everySetting.encodeToJsonElement(config.copy(profiles = profiles)).jsonObject
    }

    /**
     * Replace the configuration file with [bytes] in one step.
     *
     * The bytes are written and forced to disk in a temporary file beside the file being replaced,
     * created owner-only on POSIX file systems, and then moved over it, atomically where the file
     * system supports that and tried again for a moment while another program holds the file
     * ([moveOverRetrying]). The temporary file shares the directory so that the move stays on one
     * file system, and is removed again when a step fails. When the configuration file is a
     * symbolic link, the file it leads to is replaced and the link is kept, as the in-place write
     * this replaced did.
     *
     * @param move Moves the temporary file to the configuration file, as [moveOver] does; one that
     *   replaces no file creates a missing one.
     */
    private fun writeAtomically(bytes: ByteArray, move: (Path, Path) -> Unit = ::moveOver) {
        val target = saveTarget()
        val directory = target.parent
        directory.createDirectories()
        val tempFile = createTempFile(directory, ".${target.name}.", ".tmp")
        try {
            FileChannel.open(tempFile, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    channel.write(buffer)
                }
                channel.force(true)
            }
            restrictPermissions(tempFile)
            moveOverRetrying(tempFile, target, move)
        } finally {
            tempFile.deleteIfExists()
        }
    }

    /**
     * The file a save replaces: the configuration file itself, or the file its chain of symbolic
     * links ends at, which may not exist yet.
     */
    private fun saveTarget(): Path {
        var target = configPath.toAbsolutePath()
        var links = 0
        while (target.isSymbolicLink()) {
            check(++links <= MAX_SYMBOLIC_LINKS) { "Too many levels of symbolic links at $configPath" }
            target = target.resolveSibling(target.readSymbolicLink())
        }
        return target
    }

    /**
     * Restrict the file at [path] to owner-read and owner-write (POSIX 600).
     *
     * Silently ignored on non-POSIX file systems (e.g. Windows NTFS) where
     * [PosixFilePermission] is not supported.
     */
    private fun restrictPermissions(path: Path) {
        try {
            path.setPosixFilePermissions(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        } catch (_: UnsupportedOperationException) {
        }
    }

    /**
     * The configuration the file holds now, read again on every call and created with the defaults
     * when the file does not exist.
     *
     * When the file cannot be read, decoded or created, returns the configuration this repository last
     * read or saved, or the defaults when it has none, and leaves the file as it is. That is for running
     * an operation with it. A change ([changeConfig]) never builds on it: the file may be readable again by
     * the time the change is saved, and the fallback would then replace what it holds.
     */
    override suspend fun getCurrentConfig(): AppConfig = withContext(ioDispatcher) {
        mutex.withLock { loadLocked().getOrElse { lastLoaded ?: AppConfig(global = GlobalConfig()) } }
    }

    /**
     * Save the active-profile selection into the configuration file, as [changeConfig] makes a change. A
     * name that no profile in the file has by then, as another program may just have removed it, is
     * refused with [ConfigurationError.profileNotFound].
     */
    override suspend fun setActiveProfile(name: String?): OperationResult<Unit> =
        changeConfig { config ->
            if (name != null && name !in config.profiles) {
                ConfigurationError.profileNotFound(name).left()
            } else {
                config.copy(activeProfile = name).right()
            }
        }.map { }

    companion object {
        /** How many symbolic links a save follows from the configuration file before it gives up. */
        private const val MAX_SYMBOLIC_LINKS = 40

        /** The name of the file beside the configuration file that [SettingsLock] locks. */
        private const val SETTINGS_LOCK_FILE = "settings.lock"

        /**
         * Get the default configuration file path.
         * Uses the platform-specific user config directory resolved by [appConfigDirectory].
         */
        fun getDefaultConfigPath(): Path = appConfigDirectory().resolve("config.json")

        /**
         * Get the default path of the file that [SettingsLock] locks, in the directory of
         * [getDefaultConfigPath].
         */
        fun getDefaultLockPath(): Path = getDefaultConfigPath().resolveSibling(SETTINGS_LOCK_FILE)
    }
}
