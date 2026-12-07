package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.enum
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel

/**
 * Clikt option group for the configuration overrides that only signing reads: the hash algorithm, the encryption
 * algorithm and the level of the signature a command makes, for a single execution.
 *
 * `sign` takes this group beside [OperationConfigOptions] and hands it to [OperationConfigOptions.resolve].
 * `timestamp` and `validate` make no signature, so they take [OperationConfigOptions] alone and refuse these
 * options rather than accept and ignore them.
 */
class SigningConfigOptions : OptionGroup(
	name = "Signing overrides",
	help = "Override the settings of the signature for this single execution"
) {
	/** Override the hash algorithm the signature digests the document with, for this operation. */
	val hashAlgorithm by option(
		"--hash-algorithm", "-H",
		help = "Hash algorithm override (${HashAlgorithm.entries.joinToString { it.name }})"
	).enum<HashAlgorithm>()

	/** Override the encryption (signing key) algorithm used for this operation. */
	val encryptionAlgorithm by option(
		"--encryption-algorithm", "-E",
		help = "Encryption algorithm override (${EncryptionAlgorithm.entries.joinToString { it.name }})"
	).enum<EncryptionAlgorithm>()

	/** Override the signature level for this operation. */
	val signatureLevel by option(
		"--signature-level", "-L",
		help = "Signature level override (${SignatureLevel.entries.joinToString { it.name }})"
	).enum<SignatureLevel>()
}
