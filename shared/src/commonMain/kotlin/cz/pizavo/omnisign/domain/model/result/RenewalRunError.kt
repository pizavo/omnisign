package cz.pizavo.omnisign.domain.model.result

import kotlinx.serialization.Serializable

/**
 * A single error captured in a [RenewalRunRecord], of a file or of a whole job.
 *
 * @property path Absolute path to the file that failed, or to the folder a glob could not reach; empty
 *   when the configuration of [job] could not be used, which is about no file.
 * @property message Human-readable reason it failed.
 * @property job Name of the renewal job that failed, or whose file did; `null` in a record written by a
 *   version that did not keep it.
 */
@Serializable
data class RenewalRunError(
    val path: String,
    val message: String,
    val job: String? = null,
)
