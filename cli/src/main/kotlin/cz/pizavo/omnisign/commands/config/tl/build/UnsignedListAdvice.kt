package cz.pizavo.omnisign.commands.config.tl.build

/**
 * The lines `config tl build compile --register` and the `create` wizard print after registering the
 * list they compiled as [name], in [profile] when one is named: the compiled list is unsigned, so
 * nothing verifies it, and how to have it verified, by signing it with an enveloped XAdES signature
 * and registering the signed file under the same name with its signing certificate.
 */
internal fun unsignedListAdvice(name: String, profile: String?): List<String> = listOf(
	"⚠️ The compiled list is unsigned, so its signature will not be verified.",
	"   To have it verified, sign it with an enveloped XAdES signature,",
	"   then: config tl add --name $name --source <signed file> --signing-cert <cert>" +
		profile?.let { " --profile $it" }.orEmpty(),
)
