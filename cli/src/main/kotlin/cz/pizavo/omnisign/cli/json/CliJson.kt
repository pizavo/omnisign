package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.json.Json

/**
 * The [Json] every `--json` output of the CLI is written with.
 *
 * It writes every property, also one that holds its default value, so each key of a command's
 * output is always there: `null` for a value the command has none of, `[]` for an empty list, and
 * `false` or `0` as they are. A script can read any documented key without first checking that it
 * exists, as it can in the server's answers.
 */
val cliJson: Json = Json { encodeDefaults = true }
