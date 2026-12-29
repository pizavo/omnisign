package cz.pizavo.omnisign.ades.policy

import arrow.core.Either
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.file.isReadableDataFile
import cz.pizavo.omnisign.domain.model.error.ValidationError
import java.io.File
import kotlin.io.path.Path

/**
 * The validation policy file that [path] names, or a [ValidationError.InvalidPolicy] when it names none, or none that
 * holds data and can be read ([isReadableDataFile]). Whether the file holds a validation policy shows only once
 * [AdESPolicy] loads it.
 */
internal fun validationPolicyFile(path: String): Either<ValidationError, File> {
	if (path.isBlank()) return ValidationError.policyFileNotSet().left()
	return runCatching { Path(path) }.getOrNull()
		?.takeIf { it.isReadableDataFile() }
		?.toFile()
		?.right()
		?: ValidationError.policyFileUnreadable(path).left()
}

/**
 * The error for a validation policy that [AdESPolicy] could not load because of [exception]: the one in the file at
 * [policyPath], or the default policy when that is `null`. The details are the first message among [exception] and
 * its causes, as the exception thrown for a file that holds no policy has none of its own.
 */
internal fun policyLoadError(policyPath: String?, exception: Throwable): ValidationError {
	val reason = generateSequence(exception) { it.cause }.firstNotNullOfOrNull { it.message }
	return if (policyPath != null) {
		ValidationError.policyFileInvalid(policyPath, reason, exception)
	} else {
		ValidationError.validationFailed(reason, exception)
	}
}
