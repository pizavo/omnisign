package cz.pizavo.omnisign.extensions

import com.github.ajalt.clikt.core.CliktError

/**
 * Standard input ended before an interactive prompt was answered, as it does when the answers come
 * from a file one line short, from a closed pipe or from no input at all, or when the user presses
 * Ctrl+D (Ctrl+Z and Enter on Windows). Every later prompt would end the same way, so the command
 * stops with status 1 instead of asking again.
 */
class InputEndedError : CliktError("The input ended before every question was answered.", statusCode = 1)
