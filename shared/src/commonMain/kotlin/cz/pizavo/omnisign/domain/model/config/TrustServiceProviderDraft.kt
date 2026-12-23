package cz.pizavo.omnisign.domain.model.config

import kotlinx.serialization.Serializable

/**
 * Draft representation of a Trust Service Provider (TSP) within a [CustomTrustedListDraft].
 */
@Serializable
data class TrustServiceProviderDraft(
    /**
     * Official name of the TSP.
     */
    val name: String,

    /**
     * Optional trade/brand name of the TSP.
     */
    val tradeName: String? = null,

    /**
     * Postal and electronic address of this provider.
     *
     * Mandatory for compilation (ETSI TS 119612 clause 5.4.3), nullable here for the same reason
     * [CustomTrustedListDraft.schemeOperatorAddress] is: a draft may be mid-authoring.
     */
    val address: TrustedListAddress? = null,

    /**
     * URL pointing to the TSP's information page or registration. Mandatory for compilation
     * (clause 5.4.4) — the schema has no way to express "this provider publishes nothing".
     */
    val infoUrl: String = "",

    /**
     * Individual trust services provided by this TSP.
     */
    val services: List<TrustServiceDraft> = emptyList()
)
