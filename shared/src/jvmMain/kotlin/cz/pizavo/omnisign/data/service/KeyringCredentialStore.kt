package cz.pizavo.omnisign.data.service

import arrow.core.left
import arrow.core.right
import com.github.javakeyring.BackendNotSupportedException
import com.github.javakeyring.Keyring
import com.github.javakeyring.PasswordAccessException
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.shownCredentialKey
import cz.pizavo.omnisign.domain.model.text.shownInMessage
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.CredentialStore
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicBoolean

private val logger = KotlinLogging.logger {}

/**
 * JVM implementation of [CredentialStore] backed by the OS native keychain.
 *
 * The resolution order is:
 * 1. **java-keyring** (Windows / macOS) — uses JNA to talk to the OS keychain natively
 *    (Windows Credential Manager, macOS Keychain).  The `dbus-java` transitive dependency
 *    is excluded at Gradle level, so the Linux backend is intentionally unavailable;
 *    Linux is handled by the next tier instead.
 * 2. **purejava/secret-service** (Linux) — communicates with the freedesktop Secret Service
 *    D-Bus API (GNOME Keyring, KDE Wallet, KeePassXC, …) via the
 *    [org.purejava:secret-service](https://github.com/purejava/secret-service) library,
 *    which is built against `dbus-java 5.x` (compatible with FileKit's transitive).
 * 3. **In-memory map** — last resort; credentials do not survive process restarts.
 *
 * A keychain that refuses to store a password makes [setPassword] return a
 * [ConfigurationError.SaveFailed]; a failed read is treated as a missing entry, and a failed delete
 * is logged as a warning.
 *
 * A service or an account that holds a NUL character names no entry, whichever keychain is in use, and
 * none is asked for it: Windows reads the name of an entry up to such a character and would so find,
 * replace or delete the entry of another account, and D-Bus allows none in a text. Nothing is found
 * under such a name, [setPassword] returns a [ConfigurationError.SaveFailed] that says why, and a
 * delete does nothing but log a warning.
 *
 * A password is unwrapped only for java-keyring, whose methods take and return bare text, and the
 * keychain holds that text as it is.
 *
 * Falling back to memory is logged at INFO when the store is built, and the first password kept
 * in memory logs a warning. A process that only reads passwords, or never touches the store at
 * all, therefore stays quiet where there is no keyring, such as in a container.
 */
class KeyringCredentialStore : CredentialStore {

    private val keyring: Keyring? = try {
        Keyring.create()
    } catch (_: BackendNotSupportedException) {
        null
    }

    private val secretServiceFallback: FreedesktopSecretServiceStore? =
        if (keyring == null) {
            try {
                val store = FreedesktopSecretServiceStore()
                if (store.isAvailable) store else null
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }

    private val memoryFallback = mutableMapOf<String, Sensitive<String>>()

    private val memoryUseWarned = AtomicBoolean(false)

    init {
        when {
            keyring != null ->
                logger.debug { "Credential store: java-keyring (native OS keychain)" }
            secretServiceFallback != null ->
                logger.debug {
                    "Credential store: purejava/secret-service (freedesktop Secret Service D-Bus API)"
                }
            else ->
                logger.info {
                    "Credential store: in memory only — no keyring service was found, so a password " +
                            "saved now is lost when the process exits"
                }
        }
    }

    /**
     * Whether a persistent credential backend is available (java-keyring or Secret Service).
     *
     * When `false` credentials are kept only in memory for the lifetime of the process.
     */
    override val isPersistent: Boolean get() = keyring != null || secretServiceFallback != null

    override fun setPassword(service: String, account: String, password: Sensitive<String>): OperationResult<Unit> =
        when {
            !namesEntry(service, account) -> ConfigurationError.passwordNameInvalid(account).left()
            keyring != null -> try {
                keyring.setPassword(service, account, password.value).right()
            } catch (e: PasswordAccessException) {
                ConfigurationError.passwordStoreFailed(e.message, e).left()
            }
            secretServiceFallback != null -> secretServiceFallback.setPassword(service, account, password)
            else -> {
                warnOnceAboutMemoryUse()
                memoryFallback["$service/$account"] = password
                Unit.right()
            }
        }

    override fun getPassword(service: String, account: String): Sensitive<String>? {
        return when {
            !namesEntry(service, account) -> null
            keyring != null -> try {
                keyring.getPassword(service, account)?.sensitive()
            } catch (_: PasswordAccessException) {
                null
            }
            secretServiceFallback != null -> secretServiceFallback.getPassword(service, account)
            else -> memoryFallback["$service/$account"]
        }
    }

    /**
     * Remove the password stored for [service] and [account].
     *
     * java-keyring reports a keychain that refuses the deletion, such as a Windows `CredDelete` error
     * or a macOS keychain that denies access, by the same [PasswordAccessException] as an entry that
     * does not exist. Either is logged as a warning that carries the keychain's own reason, rather than
     * thrown, so that a password the keychain kept does not go unnoticed.
     */
    override fun deletePassword(service: String, account: String) {
        when {
            !namesEntry(service, account) -> logger.warn {
                "Did not delete credential for ${shownCredentialEntry(service, account)}: " +
                        "no entry has a name with a NUL character"
            }
            keyring != null -> try {
                keyring.deletePassword(service, account)
            } catch (e: PasswordAccessException) {
                logger.warn(e.showingAccount(account)) {
                    "Failed to delete credential via the OS keychain for ${shownCredentialEntry(service, account)}"
                }
            }
            secretServiceFallback != null -> secretServiceFallback.deletePassword(service, account)
            else -> memoryFallback.remove("$service/$account")
        }
    }

    /**
     * This exception with [account] in its message written as the log line writes it, since java-keyring names
     * the entry the keychain of macOS lacks by its whole account. An exception that does not name it, or whose
     * account is shown as it is, is returned unchanged.
     */
    private fun PasswordAccessException.showingAccount(account: String): PasswordAccessException {
        val shownAccount = shownInMessage(shownCredentialKey(account))
        val reason = message.orEmpty()
        if (shownAccount == account || account !in reason) return this
        val shown = PasswordAccessException(reason.replace(account, shownAccount))
        shown.stackTrace = stackTrace
        return shown
    }

    /** Whether [service] and [account] can name an entry of a keychain: neither holds a [NAME_TERMINATOR]. */
    private fun namesEntry(service: String, account: String): Boolean =
        NAME_TERMINATOR !in service && NAME_TERMINATOR !in account

    /**
     * Warn, the first time only, that a password is going into memory and will not outlive the
     * process — the point at which the missing keyring costs the user something.
     */
    private fun warnOnceAboutMemoryUse() {
        if (!memoryUseWarned.compareAndSet(false, true)) return
        logger.warn {
            "No keyring service was found, so the password is kept in memory only and is lost when " +
                    "the process exits. On Linux, start a Secret Service provider such as GNOME Keyring, " +
                    "KWallet or KeePassXC."
        }
    }

    private companion object {
        /** The character at which the keychain of Windows, which takes a name as a C string, stops reading it. */
        const val NAME_TERMINATOR = '\u0000'
    }
}
