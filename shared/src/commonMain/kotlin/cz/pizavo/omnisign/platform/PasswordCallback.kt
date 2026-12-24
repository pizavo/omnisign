package cz.pizavo.omnisign.platform

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.Sensitive

/**
 * Callback interface for requesting password/PIN from user.
 *
 * Each JVM entry point binds the implementation that can reach its user:
 * - The CLI binds `CliPasswordCallback`, which prompts on the terminal and reads the answer without
 *   showing it.
 * - The desktop app binds `ComposePasswordCallback`, which shows a dialog. Its headless `renew` mode
 *   binds a callback that always returns `null`.
 * - The server binds `ServerPasswordCallback`, which always returns `null`, as nobody is there to
 *   answer.
 *
 * The web app binds none, as the server does the signing. The CLI registers its own in Koin so:
 * ```kotlin
 * single<PasswordCallback> { CliPasswordCallback(terminal) }
 * ```
 */
interface PasswordCallback {
    /**
     * Request password/PIN from user.
     *
     * Blocks the calling thread until the user has answered, so never call it on a UI thread: the
     * desktop app could not show the dialog the call waits for, and would hang.
     *
     * The implementation puts both texts into the language of its user: the desktop app into the one
     * the app is set to while the dialog is shown, the CLI into English.
     *
     * @param prompt Message to display to the user
     * @param title Dialog title, for implementations that show one
     * @return Password entered by user, exactly as entered, or null if cancelled or if there is
     *   nobody to ask. It is unwrapped only for the library that opens the token, the keystore or
     *   the connection with it.
     */
    fun requestPassword(prompt: LocalizableText, title: LocalizableText): Sensitive<String>?
}

