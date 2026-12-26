package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel

/**
 * What DSS reads back out of a signed document about the signature added to it last, the one a
 * signing operation has just made, and about those it held before; see [readCreatedSignature].
 *
 * @property id The identifier DSS gives the signature, the `S-…` one under which a validation
 *   report of the document lists it.
 * @property level The PAdES baseline level the signature reached, or `null` when it is outside the
 *   four baseline levels.
 * @property brokenSigners The signers of the other signatures in the document that do not verify
 *   ([isBroken]), `null` for one whose certificate is missing.
 */
internal data class CreatedSignature(
	val id: String,
	val level: SignatureLevel?,
	val brokenSigners: List<String?> = emptyList(),
)
