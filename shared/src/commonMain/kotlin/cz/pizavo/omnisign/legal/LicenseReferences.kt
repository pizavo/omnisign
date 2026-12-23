package cz.pizavo.omnisign.legal

/**
 * SPDX identifier of the licence OmniSign itself is distributed under.
 *
 * Published alongside the third-party credits so a caller can tell the application's own terms
 * apart from those of the libraries it bundles.
 */
const val OMNISIGN_LICENSE_ID: String = "AGPL-3.0-or-later"

/** OmniSign's repository, whose front page shows the source of the `main` branch. */
private const val OMNISIGN_REPOSITORY_URL: String = "https://github.com/pizavo/omnisign"

/**
 * Location of OmniSign's own source code, as the package that shows it was built from.
 *
 * The GNU AGPL requires a user interacting with the program over a network to be offered the
 * corresponding source, which is why this travels in the `GET /api/v1/credits` response rather
 * than only in the packaged `LICENSE.md`. The `main` branch moves on while a package stays in use,
 * so a released one is given the source under its own tag.
 *
 * @param surface Surface tag of the package: `cli`, `server`, `desktop` or `web`.
 * @param releaseVersion Version the package was released as, or `null` for any other build, which
 *   has no tag and is given the repository, showing `main`.
 */
fun omniSignSourceUrl(surface: String, releaseVersion: String?): String =
	if (releaseVersion == null) OMNISIGN_REPOSITORY_URL
	else "$OMNISIGN_REPOSITORY_URL/tree/${releaseTag(surface, releaseVersion)}"

/**
 * Location of the full, generated third-party notices of the package that shows it.
 *
 * Every surface points here for the complete list — including the verbatim attribution notices
 * the shipped artifacts carry — rather than reproducing all of it in a dialog or a terminal. The
 * components and their versions change between releases, so a released package is given the notices
 * under its own tag.
 *
 * @param surface Surface tag of the package: `cli`, `server`, `desktop` or `web`.
 * @param releaseVersion Version the package was released as, or `null` for any other build, which
 *   has no tag and is given the notices of the `main` branch.
 */
fun thirdPartyNoticesUrl(surface: String, releaseVersion: String?): String {
	val ref = releaseVersion?.let { releaseTag(surface, it) } ?: "main"
	return "$OMNISIGN_REPOSITORY_URL/blob/$ref/THIRD-PARTY.md"
}

/**
 * The git tag that the release workflow of [surface] puts on the commit it built [version] from. The
 * tag series of each package has the package's surface tag for its prefix.
 */
private fun releaseTag(surface: String, version: String): String = "$surface/v$version"
