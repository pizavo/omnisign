package cz.pizavo.omnisign.cli

/**
 * Global output configuration propagated from the root [cz.pizavo.omnisign.Omnisign]
 * command to every subcommand via [com.github.ajalt.clikt.core.Context.findOrSetObject].
 *
 * @property json When true, commands emit structured JSON instead of human-readable text.
 * @property verbose When true, the user asked for extra output beyond the default
 *   (any of `--verbose`, `--debug`, `--debug-extended`). Subcommands gate optional
 *   detail on this.
 * @property debug When true, the Logback root level was lowered to DEBUG for this
 *   invocation (passed via `--debug` or implied by `--debug-extended`). Implies [verbose].
 * @property extended When true, `--debug-extended` was passed; third-party library
 *   loggers (DSS, Apache) were also lowered to DEBUG. Implies [debug] and [verbose].
 * @property quiet When true, `--quiet` was passed: sign and timestamp leave out their result
 *   summary, validate its report, and renew every line but those of the files that failed or
 *   can no longer be renewed and the warnings of renewed files, and `config tl add` and `remove`
 *   and `config tl build compile`, `delete`, `tsp` and `service` their confirmations, keeping
 *   their warnings. JSON output is never trimmed.
 *   The root command refuses it together with any of the flags that set [verbose].
 */
data class OutputConfig(
    val json: Boolean = false,
    val verbose: Boolean = false,
    val debug: Boolean = false,
    val extended: Boolean = false,
    val quiet: Boolean = false,
)

