package cz.pizavo.omnisign.data.repository

import org.bouncycastle.asn1.x500.RDN
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.style.BCStyle

/**
 * BouncyCastle's own way to read, write and compare the names in certificates, which also checks the current
 * [DocumentWork] as it compares two.
 *
 * Two names are the same whatever the order of their parts, so when they do not match part by part, BouncyCastle
 * writes all parts of both anew to look for each of them in the other name. That takes long for a name of thousands
 * of parts, such as the name of an issuer that a timestamp gives in another order than its certificate does, and a
 * document can have the same two names compared again and again. So the time is looked at before each comparison,
 * which takes less than a microsecond, and now and then while BouncyCastle goes through the parts.
 */
class WorkCheckingNameStyle : BCStyle() {

	override fun areEqual(name1: X500Name, name2: X500Name): Boolean {
		DocumentWork.current()?.check()
		return super.areEqual(name1, name2)
	}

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
