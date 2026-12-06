package cz.pizavo.omnisign.auth

/**
 * One address of a GitHub account, as the account's email list reports it (see
 * [OidcUserInfoService.fetchGitHubEmails]).
 *
 * @property email The address, spelled as GitHub lists it.
 * @property verified Whether GitHub has verified the address, or `null` when the list says
 *   nothing about it.
 * @property primary Whether the address is the account's primary one.
 */
data class GitHubEmail(
    val email: String,
    val verified: Boolean?,
    val primary: Boolean,
)

/**
 * Choose, from a GitHub account's addresses, the one a login is judged and signed in by under
 * [allowedEmailDomains], a list of concrete domains.
 *
 * GitHub's user API reports only the public profile address, which is missing when the user keeps
 * every address private and may be a personal one, while the email list holds all of them. Only
 * an address in one of [allowedEmailDomains] is chosen, matched as [isEmailDomainAllowed] matches
 * it. A verified one comes first, the primary address before the others, which follow in the
 * list's order. When none of them is verified, the primary or else the first address in the
 * domains is chosen anyway, so that the login is refused for the address being unverified rather
 * than for its domain.
 *
 * @receiver The account's addresses, in the order GitHub lists them.
 * @param allowedEmailDomains The provider's `allowedEmailDomains`, a list of concrete domains.
 * @return The chosen address, or `null` when none of the account's addresses is in the domains.
 */
internal fun List<GitHubEmail>.chooseLoginEmail(allowedEmailDomains: List<String>): GitHubEmail? {
    val inDomains = filter { isEmailDomainAllowed(it.email, allowedEmailDomains) }
    val verified = inDomains.filter { it.verified == true }
    return verified.firstOrNull { it.primary }
        ?: verified.firstOrNull()
        ?: inDomains.firstOrNull { it.primary }
        ?: inDomains.firstOrNull()
}
