package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.text.shownCredentialKey
import cz.pizavo.omnisign.domain.model.text.shownInMessage

/**
 * How a log line names the entry of a credential store that holds the password of [service] and [account].
 * The account is often made of a username and an address, which a file may have given: both are shown as
 * [shownInMessage] writes them, and the address without the credentials it may hold ([shownCredentialKey]).
 */
internal fun shownCredentialEntry(service: String, account: String): String =
	"service=${shownInMessage(service)} account=${shownInMessage(shownCredentialKey(account))}"
