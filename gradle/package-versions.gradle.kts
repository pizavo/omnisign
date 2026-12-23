/**
 * Returns the version the Windows and macOS packages of the release [version] carry, which takes exactly three
 * numbers: the pre-release suffix is left out, and a number that is missing is `0`.
 *
 * `1.5.0`, `1.5.0-pre.1` and `1.5` all give `1.5.0`, so a pre-release has the version of its final release. That does
 * no harm: the Windows installers replace an app of their own version, and macOS installs the same version again.
 */
fun nativePackageVersion(version: String): String {
	val numbers = version.substringBefore('-').split('.').mapNotNull(String::toIntOrNull)
	return List(3) { numbers.getOrElse(it) { 0 } }.joinToString(".")
}

/**
 * Returns the version the DEB and the RPM of the release [version] carry, by which apt and dnf tell an upgrade: `1.5.0`
 * for a final release and `1.5.0~pre.1` for the pre-release `1.5.0-pre.1`.
 *
 * dpkg and rpm both sort a `~` before everything else, the end of the version included, so a pre-release is older than
 * its final release, which then upgrades it, and newer than every release before. Without the suffix the two had the
 * same version, and apt and dnf took the final release for installed already. The `-` cannot stay: rpm forbids it in a
 * version, and dpkg takes what follows it for the package's revision, which would make the pre-release the newer one.
 * For the same reason any other `-` in the suffix becomes a `.`. The rest of what the name of a release may hold,
 * letters, digits and dots, is allowed in both formats.
 */
fun linuxPackageVersion(version: String): String {
	val suffix = version.substringAfter('-', missingDelimiterValue = "")
	return nativePackageVersion(version) + if (suffix.isEmpty()) "" else "~${suffix.replace('-', '.')}"
}

/**
 * The versions the packages of this build carry, which the build scripts of the CLI and the desktop app read: DEB and
 * RPM take `extra["linuxPackageVersion"]`, every other package and the app-images `extra["nativePackageVersion"]`.
 */
extra["nativePackageVersion"] = nativePackageVersion(project.version.toString())
extra["linuxPackageVersion"] = linuxPackageVersion(project.version.toString())

/**
 * Hands releases to the specs, each with the version its DEB and RPM carry, in the order in which dpkg and rpm have to
 * put them, for `LinuxPackageVersionTest`. Packages of `1.22.0` and `1.23.0` are published.
 */
tasks.withType<Test>().configureEach {
	val releases = listOf(
		"1.22.0", "1.23.0", "1.23.1-pre.1", "1.23.1", "1.24.0-hot-fix.1", "1.24.0-pre.1", "1.24.0-pre.2",
		"1.24.0-pre.10", "1.24.0-rc.1", "1.24.0", "1.24.1-pre.1", "2.0.0-pre.1", "2.0.0",
	)
	val packageVersions = releases.joinToString("|") { "$it=${linuxPackageVersion(it)}" }
	systemProperty("omnisign.test.linuxPackageVersions", packageVersions)
}
