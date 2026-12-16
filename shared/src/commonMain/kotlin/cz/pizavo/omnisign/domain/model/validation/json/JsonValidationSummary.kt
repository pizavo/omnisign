package cz.pizavo.omnisign.domain.model.validation.json

import kotlinx.serialization.Serializable

/**
 * Serializable DTO for the validation summary counters.
 *
 * @property total Total number of signatures.
 * @property passed Number of signatures with TOTAL_PASSED indication.
 * @property failed Number of signatures with TOTAL_FAILED indication.
 * @property indeterminate Number of signatures with INDETERMINATE indication.
 */
@Serializable
data class JsonValidationSummary(
    val total: Int,
    val passed: Int,
    val failed: Int,
    val indeterminate: Int,
)
