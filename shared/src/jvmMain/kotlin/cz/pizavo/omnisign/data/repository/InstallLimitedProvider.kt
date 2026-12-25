package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.spi.DSSSecurityProvider
import org.apache.pdfbox.pdmodel.encryption.SecurityProvider
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

/**
 * BouncyCastle's provider of cryptography, except that certificates are read by a [WorkCheckingCertificateFactory]
 * and the parameters of RSASSA-PSS signatures by [LimitedPssParameters].
 *
 * It is one that OmniSign makes, because a provider never looks for another service of a kind that it has once
 * given out.
 */
private val limitedProvider by lazy {
	BouncyCastleProvider().apply {
		put("CertificateFactory.X.509", WorkCheckingCertificateFactory::class.java.name)
		put("AlgorithmParameters.PSS", LimitedPssParameters::class.java.name)
	}
}

/**
 * Have DSS, PDFBox, BouncyCastle and Java use [limitedProvider] from now on wherever they use BouncyCastle's
 * provider, and return it.
 *
 * Java knows a provider by its name and takes only one of each. So where another one of BouncyCastle's has come
 * first, there is none for a moment while this exchanges them. Each app therefore calls this first of all
 * ([LimitedKeyConverter.installAtStart]). From then on it is the one that DSS and PDFBox find, and nothing is
 * exchanged.
 */
internal fun installLimitedProvider(): BouncyCastleProvider {
	if (Security.getProvider(limitedProvider.name) !== limitedProvider) {
		Security.removeProvider(limitedProvider.name)
		Security.addProvider(limitedProvider)
	}
	DSSSecurityProvider.setSecurityProvider(limitedProvider)
	SecurityProvider.setProvider(limitedProvider)
	return limitedProvider
}
