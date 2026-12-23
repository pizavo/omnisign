package cz.pizavo.omnisign.domain.model.config

import kotlinx.serialization.Serializable

/**
 * Draft representation of a single trust service within a [TrustServiceProviderDraft].
 */
@Serializable
data class TrustServiceDraft(
    /**
     * Human-readable name of the service.
     */
    val name: String,

    /**
     * Service type identifier URI (e.g. `http://uri.etsi.org/TrstSvc/Svctype/CA/QC`).
     */
    val typeIdentifier: String,

    /**
     * Service status URI (e.g. `http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted`).
     */
    val status: String,

    /**
     * Path to the PEM or DER certificate file that represents the service's digital identity.
     */
    val certificatePath: String,

    /**
     * When the service's status began, set when a list is first compiled with it and kept for every
     * later one (see [withStatusStarts]). `null` until then, and in a draft saved or exported by a
     * version that did not keep it, whose next compiled list begins the status.
     */
    val statusStart: TrustServiceStatusStart? = null
)
