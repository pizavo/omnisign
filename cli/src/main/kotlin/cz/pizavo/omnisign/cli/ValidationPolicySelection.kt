package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import java.nio.file.Path

/**
 * The validation policy a config command stores for its `--validation-policy` [policy] and its
 * `--validation-policy-file` [policyFile]: [policy] when it is given, the custom policy
 * ([ValidationPolicyType.CUSTOM_FILE]) when only [policyFile] is, and `null`, which keeps the stored
 * policy, when neither is.
 *
 * The custom policy validates against its file and nothing else, so a command never stores it without
 * one, after which validation would refuse every document until a file was set. Nor does it store a
 * file that another policy would leave unused while the user takes it to apply.
 *
 * @param fileInEffect Reads the policy file the configuration being changed uses without [policyFile]:
 *   its own, or for a profile without one, the global configuration's. It is called only when [policy]
 *   is the custom policy and [policyFile] is not given.
 * @throws ProgramResult with status 1, after printing why and what to do instead, when [policyFile] is
 *   given with a policy other than the custom one, or the custom policy is given while neither
 *   [policyFile] nor [fileInEffect] names a file.
 */
suspend fun CliktCommand.requireUsableValidationPolicy(
	policy: ValidationPolicyType?,
	policyFile: Path?,
	fileInEffect: suspend () -> String?,
): ValidationPolicyType? {
	if (policyFile != null && policy != null && policy != ValidationPolicyType.CUSTOM_FILE) {
		echo(
			"❌ --validation-policy-file is the file of the ${ValidationPolicyType.CUSTOM_FILE} policy, and " +
					"--validation-policy selects $policy, so nothing was saved. Give only one of them.",
			err = true
		)
		throw ProgramResult(1)
	}
	if (policy == ValidationPolicyType.CUSTOM_FILE && policyFile == null && fileInEffect().isNullOrBlank()) {
		echo(
			"❌ The ${ValidationPolicyType.CUSTOM_FILE} policy validates against a policy file, and none is " +
					"set, so nothing was saved. Give the file with --validation-policy-file.",
			err = true
		)
		throw ProgramResult(1)
	}
	return policy ?: policyFile?.let { ValidationPolicyType.CUSTOM_FILE }
}
