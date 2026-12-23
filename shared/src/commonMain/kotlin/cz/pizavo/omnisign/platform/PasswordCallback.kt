package cz.pizavo.omnisign.platform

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
     * @param prompt Message to display to the user
     * @param title Dialog title (optional, mainly for GUI implementations)
     * @return Password entered by user, or null if cancelled or if there is nobody to ask
     */
    fun requestPassword(prompt: String, title: String = "Password Required"): String?
}

