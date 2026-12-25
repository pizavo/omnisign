package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.value.commonNameOf
import javax.security.auth.x500.X500Principal

/**
 * Extract the Common Name (CN) from an [X500Principal], falling back to the full
 * distinguished name when no CN attribute, or only a blank one, is present.
 *
 * The CN is typically the most recognizable part of a certificate subject
 * (e.g. "PostSignum Qualified CA 4") and is suitable for display alongside the
 * technical DSS identifier.
 *
 * The CN is read by [commonNameOf] from the same RFC 2253 form of the name that the
 * certificate list and the certificate alias read it from, so a subject with several CN
 * attributes, such as `CN=Jan Novák,CN=Users,DC=firma,DC=cz` from an Active Directory CA,
 * is named by its first one, `Jan Novák`, here as there.
 *
 * @param principal The certificate subject principal.
 * @return The CN value, or the full RFC 2253 DN when the CN is absent.
 */
internal fun extractSubjectCN(principal: X500Principal): String =
	commonNameOf(principal.name) ?: principal.name
