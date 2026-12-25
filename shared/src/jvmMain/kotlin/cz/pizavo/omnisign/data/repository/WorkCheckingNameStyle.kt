package cz.pizavo.omnisign.data.repository

import org.bouncycastle.asn1.x500.RDN
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.style.BCStyle

/**
 * BouncyCastle's own way to read, write and compare the names in certificates, which also checks the current
 * [DocumentWork] as it compares two.
 *
 * Two names are the same whatever the order of their parts, so BouncyCastle looks for each part of one among those
 * of the other. That takes long for a name of thousands of parts, such as the name of an issuer that a timestamp
 * gives in another order than its certificate does.
 */
class WorkCheckingNameStyle : BCStyle() {

	override fun rdnAreEqual(rdn1: RDN, rdn2: RDN): Boolean {
		DocumentWork.current()?.step()
		return super.rdnAreEqual(rdn1, rdn2)
	}

	companion object {
		/**
		 * Have the names that BouncyCastle reads from now on compared like this, unless something has set a style
		 * other than the one BouncyCastle starts with.
		 */
		fun install() {
			if (X500Name.getDefaultStyle() === INSTANCE) X500Name.setDefaultStyle(WorkCheckingNameStyle())
		}
	}
}
