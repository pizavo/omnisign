package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo

/**
 * These certificates without those that [allowedAliases], the server's `operations.certificateAliases`, does not
 * allow to sign.
 *
 * A certificate can have a further alias that names it alone ([AvailableCertificateInfo.otherAliases]): the one an
 * earlier version listed it under, or the one with a fingerprint that it had while another certificate of its token
 * shared the rest. When the server allows that one, the certificate is listed under it, as a sign request may name
 * only an alias the server allows, and signing takes that alias too.
 *
 * An allowed alias that two certificates of a token share allows neither, as nothing tells which one was meant.
 */
internal fun List<AvailableCertificateInfo>.allowedBy(allowedAliases: List<String>): List<AvailableCertificateInfo> =
	mapNotNull { certificate ->
		if (certificate.alias in allowedAliases) {
			certificate
		} else {
			allowedAliases.firstOrNull { it in certificate.otherAliases }?.let { certificate.copy(alias = it) }
		}
	}
