# OmniSign CLI

Command-line interface for **OmniSign** — a multiplatform digital signature tool built on the
[EU Digital Signature Service (DSS)](https://ec.europa.eu/digital-building-blocks/DSS/webapp-demo/doc/dss-documentation.html).
Supports PAdES BASELINE B / B-T / B-LT / B-LTA signing, validation, timestamping, and certificate discovery.

## Building

### Fat JAR (recommended for distribution)

```shell
# Linux / macOS
./gradlew :cli:shadowJar

# Windows
.\gradlew.bat :cli:shadowJar
```

The self-contained JAR is written to `cli/build/libs/omnisign-<version>.jar`.

### Run directly via Gradle

```shell
# Linux / macOS
./gradlew :cli:run --args="<command> [options]"

# Windows
.\gradlew.bat :cli:run --args="<command> [options]"
```

### Native distribution (zip / tar)

```shell
# Linux / macOS
./gradlew :cli:installDist

# Windows
.\gradlew.bat :cli:installDist
```

Launch scripts are generated in `cli/build/install/omnisign/bin/`.

## Running

```shell
java -jar omnisign-<version>.jar <command> [options]
```

Or, when using the `install` distribution:

```shell
# Linux / macOS
./cli/build/install/omnisign/bin/omnisign <command> [options]

# Windows
.\cli\build\install\omnisign\bin\omnisign.bat <command> [options]
```

## Installation

### Windows — MSI installer

The MSI installer registers `omnisign` in PATH automatically.
During installation, once you accept the licence, a dialog lets you choose
between a system-wide installation (Program Files, system PATH, requires
elevation) and a per-user installation (LocalAppData, user PATH, no elevation).
The CLI goes into an `omnisign-cli` folder there; the installer asks for no
other folder, as its uninstaller deletes the folder with everything in it.

### Linux — DEB / RPM

Both packages install the application to `/opt/omnisign-cli/` and put the
`omnisign` command on the `PATH` as `/usr/bin/omnisign`.
The distinct `omnisign-cli` package name lets the CLI coexist with the desktop
application (package `omnisign`, installed under `/opt/omnisign/`).

```shell
# Debian / Ubuntu
sudo apt install ./omnisign-cli_<version>_amd64.deb

# Fedora / RHEL
sudo dnf install ./omnisign-cli-<version>-1.x86_64.rpm
```

### macOS — PKG installer (recommended)

The `.pkg` installer places the application in `/Applications/omnisign-cli/omnisign.app`
and creates a `/usr/local/bin/omnisign` symlink so the command is available
in every new terminal session. It also installs an `omnisign-uninstall`
helper (see [Uninstalling on macOS](#uninstalling-on-macos)).

### macOS — DMG disk image

The `.dmg` is a drag-to-Applications disk image and **does not** register
`omnisign` in PATH. If you prefer the DMG, create the symlink manually:

```shell
ln -s /Applications/omnisign-cli/omnisign.app/Contents/MacOS/omnisign /usr/local/bin/omnisign
```

Or use the `.pkg` installer instead.

### Portable app-images (Windows / Linux)

App-image archives do not modify PATH. Run the binary directly from the
extracted directory or add it to PATH manually.

### macOS Gatekeeper note

The macOS packages are currently unsigned. On first launch macOS may show an
"unidentified developer" warning. You can bypass it with:

```shell
xattr -cr /Applications/omnisign-cli/omnisign.app
```

Or allow it under **System Settings → Privacy & Security → Open Anyway**; since
macOS 15, right-clicking the application and choosing **Open** no longer offers
that bypass.
Code signing requires an Apple Developer ID certificate
(separate from PGP/X.509, obtained through the
[Apple Developer Program](https://developer.apple.com/programs/)).

### Uninstalling on macOS

The `.pkg` installer places an `omnisign-uninstall` command in
`/usr/local/bin`. Running it removes the application, the PATH symlink,
and the uninstaller itself:

```shell
omnisign-uninstall
```

To uninstall manually (e.g., after a DMG installation):

```shell
rm -f /usr/local/bin/omnisign
rm -rf /Applications/omnisign-cli
```

## Environment Variables

Every option can also be read from an environment variable. The name is `OMNISIGN_`, then the
command path, then the option's long name, upper-cased with dashes turned into underscores:
`--timestamp-url` on `sign` is `OMNISIGN_SIGN_TIMESTAMP_URL`, and the root `--json` flag is
`OMNISIGN_JSON`.

The two secret options are the exception. Their names are fixed, so one variable serves every
command that takes the option:

| Variable                      | Option                                                      |
|-------------------------------|-------------------------------------------------------------|
| `OMNISIGN_TIMESTAMP_PASSWORD` | `--timestamp-password` on `sign`, `timestamp` and `validate` |
| `OMNISIGN_KEYSTORE_PASSWORD`  | `--keystore-password` on `sign` and `certificates list`     |

Explicit command-line options always take precedence over environment variables. A secret from the
environment is used exactly as it is set, so `-` prompts only on the command line.

On Linux and macOS, a secret can be kept in a file instead, named by the variable with `_FILE` appended,
such as `OMNISIGN_KEYSTORE_PASSWORD_FILE=/run/secrets/keystore-password`; under systemd, a credential
named like the variable is read too. The file must be a regular file of at most 64 KiB, not on an overlay
file system, and owned either by the user running `omnisign` with mode `0600` or stricter, or by `root`
with mode `0640` or stricter. A secret set in more than one of these places is refused. Windows takes
only the variable.

## Command Reference

### Top-level

```
omnisign [global-flags] [command]
```

| Global flag         | Description                                                                                                                                            |
|---------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------|
| `--json`            | Emit machine-readable JSON instead of text from `sign`, `timestamp`, `validate`, `renew`, `certificates list`, `credits` and the lists below           |
| `--verbose`         | Enable INFO-level logging to stderr                                                                                                                    |
| `--debug`           | Enable DEBUG-level logging to stderr (most detail)                                                                                                     |
| `--debug-extended`  | Also lower DSS / Apache library loggers to DEBUG (implies `--debug`)                                                                                   |
| `--quiet`           | Print only failures and warnings from `sign`, `timestamp`, `validate`, `renew` and `config tl` (see below); not with the logging flags                 |
| `--log-file <path>` | Also write this run's log to the given file (appended, in addition to stderr)                                                                          |
| `-v, --version`     | Print the application version and exit                                                                                                                 |

All options can also be set via `OMNISIGN_`-prefixed environment variables (see
[Environment Variables](#environment-variables)).

`--json` also changes the output of `algorithms hash list`, `algorithms encryption list`,
`config tl list`, `config tl build list` and `config tl build show`: each writes one JSON object
with `success`, its list or draft, and `error`, and nothing else to stdout. The CLI guide documents
the keys of each.

With `--quiet`, `sign` and `timestamp` leave out their result summary, `validate` prints nothing
unless the document cannot be validated (the exit status gives the verdict), and `renew` prints only
the files that failed or whose deadline has passed, each under its job's name, and every file's
warnings. `config tl add` and `remove` and `config tl build compile`, `delete`, `tsp add` and
`remove` and `service add` and `remove` leave out their confirmations and keep their warnings, on
stderr. Other commands print as usual, and `--json` output stays complete. A command that passes
`--quiet` with `--verbose`, `--debug` or `--debug-extended` stops with a usage error and status 1.

| Command        | Description                                                                               |
|----------------|-------------------------------------------------------------------------------------------|
| `validate`     | Validate a signed PDF document                                                            |
| `sign`         | Sign a PDF document with a PAdES digital signature                                        |
| `timestamp`    | Extend a signed PDF to a higher PAdES level                                               |
| `renew`        | Run configured renewal jobs (bring PDFs up to B-LTA and re-timestamp expiring ones)       |
| `algorithms`   | List supported cryptographic algorithms                                                   |
| `certificates` | Discover and inspect available signing certificates                                       |
| `config`       | Manage application configuration (profiles, trusted lists, trusted certificates, PKCS#11) |
| `credits`      | List the third-party components this package distributes, with their licences             |
| `diagnose`     | Run read-only diagnostic probes over OmniSign subsystems (e.g. PKCS#11 discovery)         |
| `schedule`     | Manage the automatic re-timestamping scheduler and renewal jobs                           |

---

### `validate` — Validate a signed PDF

```
omnisign validate -f <file> [options]
```

| Option                     | Description                                                                                                                          |
|----------------------------|--------------------------------------------------------------------------------------------------------------------------------------|
| `-f, --file <path>`        | **(Required)** Path to the PDF file to validate                                                                                      |
| `-p, --policy <path>`      | Path to a custom ETSI validation policy XML file                                                                                     |
| `--profile <name>`         | Use a named configuration profile for this operation; one that does not exist is refused                                             |
| `-d, --detailed`           | Also print the DSS ID of each signature and timestamp, every certificate's full parsed dump, and the resolved configuration          |
| `--report-out <path>`      | Write the raw DSS validation report to this file, which must be neither the PDF nor the policy file                                  |
| `--report-format <format>` | Format of the report written by `--report-out` (`XML_DETAILED`, `XML_SIMPLE`, `XML_DIAGNOSTIC`, `XML_ETSI`). Default: `XML_DETAILED` |

Supports all [config overrides](#config-overrides) except `-H`, `-E` and `-L`, which only `sign` takes.

**Examples:**

```shell
omnisign validate -f contract.pdf
omnisign validate -f contract.pdf --detailed
omnisign validate -f contract.pdf --report-out report.xml --report-format XML_SIMPLE
omnisign validate -f contract.pdf --profile university --validation-policy CUSTOM_FILE -p policy.xml
```

**Sample output:**

```
OmniSign — Validation Report
════════════════════════════════════════
Document:        thesis-signed.pdf
Validation time: Sun, 22 March 2026, 14:59:25 (+01:00)
Overall result:  VALID

── Signature 1 of 1 ──
  Indication:     TOTAL_PASSED
  Signed by:      John Doe
  Level:          PAdES-BASELINE-T
  Time:           Sat, 21 March 2026, 21:43:08 (+01:00)
  Hash algorithm: SHA512
  Encryption:     RSA
  Warnings:
    • The signing certificate does not have an expected key-usage!
  Qualification Errors:
    • Unable to build a certificate chain up to a trusted list!

  Certificate:
    Subject:      C=CZ,O=Example University,CN=John Doe
    Issuer:       C=GR,O=Example CA,CN=CA RSA 1
    Serial:       73660465370300728244807694835464941913
    Valid from:   Fri, 12 September 2025
    Valid to:     Sun, 12 September 2027
    Key usages:   DIGITAL_SIGNATURE
    Public key:   RSA
    SHA-256:      9F:86:D0:81:88:4C:7D:65:9A:2F:EA:A0:C5:5A:D0:15:A3:BF:4F:1B:2B:0B:82:2C:D1:5D:6C:15:B0:F0:0A:08
  Certificate chain:
    Certificate Authority: CA RSA 1 [trusted via Global trust store]
    Signing certificate: John Doe

  Timestamps (1):
    1. Signature timestamp
      Indication:      TOTAL_PASSED
      Production time: Sat, 21 March 2026, 21:43:08 (+01:00)
      TSA:             C=CZ,O=TSA Provider,CN=tsa.example.com
      EU LOTL:         Yes
      Certificate chain:
        Certificate Authority: Example TSA CA [trusted via EU LOTL]
        Timestamp certificate: tsa.example.com

── Trusted List Warnings ──
  ⚠ Could not refresh 1 trusted list (eidas.gov.ie). Qualification assessment for certificates from these sources may be incomplete.
```

**Output notes**

*Errors, warnings, and information:* Each signature and timestamp may contain
`Errors`, `Warnings`, and `Information` sections, and a signature has three more for its
eIDAS qualification, such as `Qualification Errors`. These are individual
constraint check results reported by the DSS validation engine (ETSI EN 319 102-1)
and do not necessarily indicate a problem with the signature itself:

- **Errors** — Constraint checks that failed according to the active validation policy.
  For example, the qualification error *"Unable to build a certificate chain up to a trusted
  list!"* means the signing certificate is not issued by any CA present in the EU LOTL or a
  registered custom trusted list. This is expected for certificates outside the eIDAS trust
  framework (e.g., institutional or self-signed certificates). The overall `VALID` result
  remains the authoritative one.
- **Warnings** — Non-critical findings. For example, *"The signing certificate does not
  have an expected key-usage!"* is reported when the certificate lacks a `nonRepudiation`
  key usage — common for S/MIME or general-purpose certificates.
- **Information** — Purely informational notes (shown by default when present,
  additional details available with `--detailed`).

*Trusted list notices:* If one or more EU member-state trusted lists cannot be reached at
validation time (e.g., due to a network error or an untrusted server certificate on the remote
host), a notice is printed at the end of the report. This does not affect the cryptographic
validity of the signature itself. Only the eIDAS qualification assessment (e.g. `AdESig-QC`)
for signing certificates issued by the affected member state may be unavailable. When using
`--json`, the equivalent information is available in the `tlWarnings` array of the validation
result object.

*INDETERMINATE timestamps in valid LTA signatures:* In a freshly created PAdES-BASELINE-LTA
document it is normal for both the signature timestamp and the archive (document) timestamp to
show `INDETERMINATE`. DSS validates each timestamp token in isolation (ETSI EN 319 102-1) before
aggregating the results into the overall indication, so the TSA certificate's revocation status
cannot always be proven at the exact timestamp production time. PDF readers (e.g., Adobe Acrobat)
use a simpler PKIX chain check and report both timestamps as valid. The `VALID` overall
result is the authoritative one. Renew the archive timestamp periodically
(`omnisign timestamp --level PADES_BASELINE_LTA`) to maintain long-term cryptographic
provability (digital continuity / re-archiving).

---

### `sign` — Sign a PDF document

```
omnisign sign -f <input> -o <output> (-c <alias> | --keystore <file>) [options]
```

| Option                        | Description                                                                                  |
|-------------------------------|----------------------------------------------------------------------------------------------|
| `-f, --file <path>`           | **(Required)** Path to the input PDF                                                         |
| `-o, --output <path>`         | **(Required)** Path for the signed output PDF; it may be the input PDF, but not the keystore or the image file |
| `-c, --certificate <alias>`   | Certificate alias to sign with (see `certificates list`). Required unless `--keystore` is given, and with it for a keystore that holds more than one key |
| `-k, --keystore <path>`       | Sign with a PKCS#12 (`.p12`/`.pfx`) keystore file instead of a discovered token              |
| `--keystore-password <pass>`  | Password for `--keystore` (in-memory only); `-` prompts, or set `OMNISIGN_KEYSTORE_PASSWORD` or `OMNISIGN_KEYSTORE_PASSWORD_FILE` |
| `-r, --reason <text>`         | Reason for signing (embedded in the signature)                                               |
| `--location <text>`           | Location of signing (embedded in the signature)                                              |
| `--contact <text>`            | Contact information of the signer (embedded in the signature)                                |
| `--no-timestamp`              | Sign without an RFC 3161 timestamp, at `PADES_BASELINE_B` whatever level the configuration names; refused with a `--signature-level` above `PADES_BASELINE_B` |
| `--allow-expired-certificate` | Allow signing with an expired certificate, which is refused otherwise (such signatures fail validation) |
| `--profile <name>`            | Use a named configuration profile for this operation; one that does not exist is refused     |
| `--visible`                   | Add a visible signature appearance                                                           |
| `--vis-page <n>`              | Page for the visible signature, from 1 to the number of pages (default: `1`)                 |
| `--vis-x <n>`                 | Distance from the left edge of the page as it is shown, in PDF user units (required with `--visible`) |
| `--vis-y <n>`                 | Distance from the top edge of the page as it is shown, in PDF user units (required with `--visible`) |
| `--vis-width <n>`             | Width in PDF user units, or `0` for that of the text or image (required with `--visible`)    |
| `--vis-height <n>`            | Height in PDF user units, or `0` for that of the text or image (required with `--visible`)   |
| `--vis-text <text>`           | Custom text inside the visible signature, in Latin, Greek or Cyrillic letters                |
| `--vis-image <path>`          | Path to a PNG or JPEG image for the visible signature                                        |

Supports all [config overrides](#config-overrides).

**Examples:**

```shell
# Sign at the configured default level (B-B out of the box) with a token certificate
omnisign sign -f thesis.pdf -o thesis-signed.pdf -c "My Qualified Certificate"

# Sign at B-LTA level with a specific certificate and a visible signature
omnisign sign -f thesis.pdf -o thesis-signed.pdf \
  -c "My Qualified Certificate" \
  --signature-level PADES_BASELINE_LTA \
  --reason "Author signature" \
  --visible --vis-x 50 --vis-y 700 --vis-width 200 --vis-height 50

# Sign with a PKCS#12 keystore file instead of a discovered token
# (--keystore-password - prompts for the password with hidden input)
omnisign sign -f thesis.pdf -o thesis-signed.pdf --keystore my-cert.p12 --keystore-password -

# Sign without a timestamp, at B-B
omnisign sign -f doc.pdf -o doc-signed.pdf -c "My Qualified Certificate" --no-timestamp
```

---

### `timestamp` — Extend a signature to a higher PAdES level

```
omnisign timestamp -f <input> -o <output> [options]
```

Supported promotion paths: **B-B → B-T → B-LT → B-LTA → B-LTA** (archival renewal).

| Option                | Description                                                                                                     |
|-----------------------|-----------------------------------------------------------------------------------------------------------------|
| `-f, --file <path>`   | **(Required)** Path to the signed input PDF                                                                     |
| `-o, --output <path>` | **(Required)** Path for the extended output PDF                                                                 |
| `-l, --level <level>` | Target PAdES level: `PADES_BASELINE_T`, `PADES_BASELINE_LT`, `PADES_BASELINE_LTA` (default: `PADES_BASELINE_T`) |
| `--profile <name>`    | Use a named configuration profile for this operation; one that does not exist is refused                        |

Supports all [config overrides](#config-overrides) except `-H`, `-E` and `-L`, which only `sign` takes;
the level to extend to is `-l, --level`.

**Examples:**

```shell
# Add a document timestamp (B-B → B-T)
omnisign timestamp -f signed.pdf -o signed-t.pdf

# Embed revocation data (B-T → B-LT)
omnisign timestamp -f signed-t.pdf -o signed-lt.pdf --level PADES_BASELINE_LT

# Add archival timestamp (B-LT → B-LTA)
omnisign timestamp -f signed-lt.pdf -o signed-lta.pdf --level PADES_BASELINE_LTA
```

---

### `renew` — Run archival renewal jobs

```
omnisign renew [options]
```

Checks each PDF the configured renewal jobs match and updates in place those that need it: a file
at B-LTA is re-timestamped when its archival timestamp is nearing expiry, and one below B-LTA is
brought up to it. A job added with `--no-promote` leaves B-B and B-T files as they are, unless an
archival timestamp in them is due.
Intended to be invoked daily by the OS scheduler registered via `schedule install`,
but can also be run manually at any time.

| Option             | Description                                                            |
|--------------------|------------------------------------------------------------------------|
| `-j, --job <name>` | Run only the named renewal job. Runs all configured jobs when omitted. |
| `--dry-run`        | Report which files need renewal without modifying any file.            |

**Examples:**

```shell
# Run all renewal jobs
omnisign renew

# Dry-run to see what would be renewed
omnisign renew --dry-run

# Run a single named job
omnisign renew --job university
```

---

### `algorithms` — List supported cryptographic algorithms

#### `algorithms hash list`

Lists all supported hash algorithms with their expiration dates and usage notes.
The algorithm name shown here is the value accepted by `--hash-algorithm` throughout the CLI.
Each date is the ETSI TS 119 312 date of the default validation policy, or the date an
`--algo-expiry-override` of the global configuration or of the profile (`-p, --profile <name>`,
or else the active one) gives it, shown as an override.

```shell
omnisign algorithms hash list
```

#### `algorithms encryption list`

Lists all supported encryption (signing key) algorithms.
The algorithm name shown here is the value accepted by `--encryption-algorithm` throughout the CLI.

```shell
omnisign algorithms encryption list
```

---

### `certificates` — Discover available certificates

#### `certificates list`

Lists the certificates available for signing from PKCS#11 hardware tokens, the Windows Certificate Store and the
macOS Keychain. A PKCS#12 file (`.p12`/`.pfx`) is not discovered; `--keystore <file>` lists its certificates
instead, and `--keystore-password` takes its password as on `sign`.

The **alias** shown here is the value to pass to `sign --certificate <alias>`, together with the same
`--keystore <file>` for a certificate of a PKCS#12 file. `sign --keystore` needs it when the file holds more
than one key.

```shell
omnisign certificates list
omnisign certificates list --keystore signer.p12
```

| Option                       | Description                                                                                                                       |
|------------------------------|-----------------------------------------------------------------------------------------------------------------------------------|
| `--no-prompt`                | Ask for no PIN and report a locked token as locked; with `--keystore`, ask for no password. For scripts and CI                    |
| `-k, --keystore <path>`      | List the certificates of this PKCS#12 (`.p12`/`.pfx`) file instead of those of the discovered tokens                              |
| `--keystore-password <pass>` | Password for `--keystore` (in-memory only); `-` prompts, or set `OMNISIGN_KEYSTORE_PASSWORD` or `OMNISIGN_KEYSTORE_PASSWORD_FILE` |

---

### `config` — Manage configuration

Configuration is stored in a plain-text file in the user's home directory.
TSA passwords are stored exclusively in the OS-native credential store (keychain) and are never written to disk.
Each is stored for its username and server, so `--timestamp-url` is given with it or before it; pointing a
configuration's URL at another server leaves it behind, with a warning, and the new server needs
`--timestamp-password`. A configuration that names the password of another server, as an imported one may, gets
none sent, with a warning in the log.
Where there is no credential store (a container, a CI runner, a server without a desktop session), `config set`
and `config profile create`/`edit` refuse `--timestamp-password`; pass the password on each run instead, with
`--timestamp-password`, `OMNISIGN_TIMESTAMP_PASSWORD`, or a file named by `OMNISIGN_TIMESTAMP_PASSWORD_FILE`.

#### `config show`

Print the current configuration including global defaults, active profile, and all named profiles.

```shell
omnisign config show
```

#### `config path`

Print the resolved configuration file path. Useful for scripting or debugging.

```shell
omnisign config path
```

#### `config date-format`

Get or set the date format used in CLI output. Run without an argument to print the current
format and a table of every available format with a worked example; pass a format name to set it.
The choice is persisted to a cross-surface preferences store, so it is honoured by the desktop app too.

```shell
omnisign config date-format               # list available formats
omnisign config date-format ISO_8601      # set the format
```

#### `config set`

Modify the global (default) configuration. Only provided options are updated.

```
omnisign config set [options]
```

| Option                                         | Description                                                                       |
|------------------------------------------------|-----------------------------------------------------------------------------------|
| `-H, --hash-algorithm <alg>`                   | Default hash algorithm (`SHA256`, `SHA384`, `SHA512`, …)                          |
| `-E, --encryption-algorithm <alg>`             | Default encryption (signing key) algorithm                                        |
| `-L, --signature-level <level>`                | Default signature level (`PADES_BASELINE_B/T/LT/LTA`)                             |
| `--timestamp-url <url>`                        | Default timestamp server (TSA) URL                                                |
| `--timestamp-username <user>`                  | Default TSA HTTP Basic username                                                   |
| `--timestamp-password <pass>`                  | Default TSA HTTP Basic password (stored in OS keychain)                           |
| `--timestamp-timeout <ms>`                     | Default TSA request timeout in milliseconds                                       |
| `--timestamp-hash-algorithm <alg>`             | Hash algorithm of timestamp requests (default `SHA512`); set `SHA256` for a server that refuses `SHA512` with `badAlg` |
| `--validation-policy <type>`                   | Default validation policy (`DEFAULT_ETSI`, `CUSTOM_FILE`)                           |
| `--validation-policy-file <file>`              | Policy file of `CUSTOM_FILE`, which it selects; stored as an absolute path        |
| `--check-revocation <bool>`                    | Enable/disable certificate revocation checking                                    |
| `--use-eu-lotl <bool>`                         | Enable/disable the EU List of Trusted Lists                                       |
| `--algo-expiration-level <level>`              | Severity of every algorithm already expired when the policy was issued, such as MD5 and SHA-1 |
| `--algo-expiration-level-after-update <level>` | Severity of every algorithm that has expired since                                |
| `--algo-expiry-override <ALG[:SIZE]=DATE>`     | Per-algorithm expiration date override (e.g. `RIPEMD160=2030-01-01`). Repeatable. |
| `--disable-hash-algorithm <alg>`               | Globally disable a hash algorithm so it cannot be selected. Repeatable.           |
| `--enable-hash-algorithm <alg>`                | Re-enable a globally disabled hash algorithm. Repeatable.                         |
| `--disable-encryption-algorithm <alg>`         | Globally disable an encryption algorithm. Repeatable.                             |
| `--enable-encryption-algorithm <alg>`          | Re-enable a globally disabled encryption algorithm. Repeatable.                   |
| `--pkcs11-probe-timeout <sec>`                 | Max seconds to wait for a single PKCS#11 library probe (1–120)                    |
| `--trusted-list-refresh-interval <hours>`      | Hours a downloaded trusted list (EU LOTL / custom) is cached before re-fetch (min 1) |
| `--proxy-host <host>`                          | HTTP proxy of online requests, without a scheme or a port                         |
| `--proxy-port <1-65535>`                       | Port of the HTTP proxy                                                            |
| `--proxy-username <user>`                      | Username the proxy asks for; an empty one removes the username and the password   |
| `--proxy-password <pass>`                      | Proxy password (stored in OS keychain; use `-` to prompt)                         |
| `--proxy-bypass <host>`                        | Host reached without the proxy. Repeatable; replaces the stored list              |
| `--clear-encryption-algorithm`                 | Remove the default encryption algorithm, so the signing key's is used             |
| `--clear-timestamp`                            | Remove the entire default timestamp server configuration                          |
| `--clear-algo-constraints`                     | Remove both expiration levels and every date override                             |
| `--clear-algo-expiry-overrides`                | Remove every per-algorithm expiration date override                               |
| `--remove-algo-expiry-override <ALG[:SIZE]>`   | Remove one expiration date override, named as `config show` lists it. Repeatable. |
| `--clear-proxy`                                | Remove the proxy                                                                  |
| `--clear-proxy-bypass`                         | Remove every host the proxy is bypassed for                                       |

A `--clear-*` or `--remove-*` flag given with an option that sets what it removes stops the command,
and nothing is saved. One pair works together: `--clear-algo-expiry-overrides` with
`--algo-expiry-override` replaces the stored overrides with the new ones.

**Example:**

```shell
omnisign config set \
  --hash-algorithm SHA512 \
  --signature-level PADES_BASELINE_LTA \
  --timestamp-url https://tsa.example.com/tsr \
  --use-eu-lotl true
```

A `<bool>` takes `true`, `yes`, `on` or `1` to turn a setting on and `false`, `no`, `off` or `0` to turn
it off, in any case, and `t`, `y`, `f` and `n` too. Any other value stops the command before anything
is saved.

Dates of `--algo-expiry-override` are written as `YYYY-MM-DD`; a date in any other form, such as
`2030`, fails the command, and nothing is saved.

`--algo-expiry-override` also takes `ALGORITHM:KEY_SIZE=DATE` to change one key-size entry of an
algorithm the validation policy dates by key size, such as `RSA:1900=2030-12-31` for the 1900-bit
RSA entry. Without a key size, such an algorithm's dates can only be moved earlier, so a weak
key never becomes acceptable again.

An override is the way to go on with one algorithm. The two expiration levels hold for every algorithm,
so `--algo-expiration-level` with anything but `FAIL` accepts signatures with MD5 and SHA-1 too, which
the command warns of on stderr. Once the date of an override has passed, the algorithm gives a warning,
as any that has expired since the validation policy was issued, or is rejected with
`--algo-expiration-level-after-update FAIL` or when that date is not after the policy's update date.

`CUSTOM_FILE` validates against the policy file `--validation-policy-file` names, and giving the file
selects `CUSTOM_FILE` too. `--validation-policy CUSTOM_FILE` without a file given or stored, and a
policy file given with another policy, fail the command, and nothing is saved. A profile that selects
`CUSTOM_FILE` without a file of its own validates against the global one.

#### `config profile` — Manage named profiles

Profiles let you store sets of configuration values that can be activated per-operation with `--profile <name>`.
`sign`, `validate` and `timestamp` exit with status 1 on a profile that does not exist, whether
`--profile` names it or it is the active profile, instead of running on the global settings alone.
No new profile may be named `none`, in any case, which `config profile use none` reads as clearing the
active profile; while a profile saved so by an earlier version exists, `use none` fails and changes nothing.

| Subcommand                               | Description                                                     |
|------------------------------------------|-----------------------------------------------------------------|
| `config profile list`                    | List all profiles                                               |
| `config profile show [name]`             | Show all settings of a profile (defaults to the active profile) |
| `config profile create <name> [options]` | Create or replace a profile                                     |
| `config profile edit <name> [options]`   | Update specific fields of an existing profile                   |
| `config profile use <name>`              | Set a profile as the default active profile; `none` clears it   |
| `config profile remove <name>`           | Delete a profile                                                |
| `config profile export <name> <file>`    | Export a profile and its trusted certificates to a ZIP archive  |
| `config profile import <file> [options]` | Import a profile from a ZIP archive or a legacy plain file      |

`create` accepts `--description`, `--hash-algorithm`, `--encryption-algorithm`, `--signature-level`,
`--timestamp-url`, `--timestamp-username`, `--timestamp-password`, `--timestamp-timeout`,
`--timestamp-hash-algorithm`, `--validation-policy`, `--validation-policy-file`, `--algo-expiration-level`,
`--algo-expiration-level-after-update`, `--algo-expiry-override` (repeatable),
`--disable-hash-algorithm` (repeatable), and `--disable-encryption-algorithm` (repeatable).

`edit` accepts the same options as `create` plus the following additional options:

| Option                                | Effect                                                                       |
|---------------------------------------|------------------------------------------------------------------------------|
| `--enable-hash-algorithm <alg>`       | Remove a hash algorithm from this profile's disabled set. Repeatable.        |
| `--enable-encryption-algorithm <alg>` | Remove an encryption algorithm from this profile's disabled set. Repeatable. |

And the following `--clear-*` flags to explicitly unset individual fields:

| Clear flag                      | Effect                                                      |
|---------------------------------|-------------------------------------------------------------|
| `--clear-description`           | Remove the profile description                              |
| `--clear-hash-algorithm`        | Fall back to the global hash algorithm                      |
| `--clear-encryption-algorithm`  | Fall back to the global encryption algorithm                |
| `--clear-signature-level`       | Fall back to the global signature level                     |
| `--clear-timestamp`             | Remove the entire timestamp server config from this profile |
| `--clear-validation-policy`     | Fall back to the global validation policy and policy file   |
| `--clear-algo-constraints`      | Fall back to the global algorithm levels and dates          |
| `--clear-algo-expiry-overrides` | Remove all per-algorithm expiration date overrides          |

A clear flag given with an option that sets what it removes, such as `--clear-timestamp` with
`--timestamp-url`, stops the command with status 1 before anything is stored or saved. One pair works
together: `--clear-algo-expiry-overrides` with `--algo-expiry-override` replaces the stored overrides
with the new ones.

`export` options:

| Option               | Description                                                                                                                 |
|----------------------|-----------------------------------------------------------------------------------------------------------------------------|
| `<name>`             | **(Required)** Name of the profile to export                                                                                |
| `<output-file>`      | **(Required)** Destination archive path (a ZIP, conventionally `.zip`)                                                      |
| `-f, --format <fmt>` | Format of the configuration inside the archive (`JSON`, `XML`, `YAML`). Inferred from the output extension, otherwise JSON. |

`import` options:

| Option               | Description                                                                                                                        |
|----------------------|------------------------------------------------------------------------------------------------------------------------------------|
| `<input-file>`       | **(Required)** Source file path: a ZIP archive or a legacy plain profile file                                                      |
| `-f, --format <fmt>` | Format of a legacy plain profile file (`JSON`, `XML`, `YAML`). Inferred from its extension when omitted; ignored for ZIP archives. |
| `-n, --name <name>`  | Override the profile name from the file. Uses the name embedded in the file when omitted.                                          |

**Examples:**

```shell
# Create a profile for university document signing
omnisign config profile create university \
  --description "University thesis signing" \
  --signature-level PADES_BASELINE_LTA \
  --hash-algorithm SHA512 \
  --timestamp-url https://tsa.university.example.com/tsr

# Make it the default active profile
omnisign config profile use university

# Show the active profile
omnisign config profile show

# Show a specific profile
omnisign config profile show university

# Sign using the profile explicitly
omnisign sign -f thesis.pdf -o thesis-signed.pdf -c "My Qualified Certificate" --profile university

# Update the TSA URL in an existing profile
omnisign config profile edit university --timestamp-url https://new-tsa.example.com/tsr

# Remove the timestamp config from a profile (fall back to global)
omnisign config profile edit university --clear-timestamp

# Export a profile to share it
omnisign config profile export university university.zip

# Import a profile on another machine
omnisign config profile import university.zip

# Import and rename
omnisign config profile import university.zip --name university-backup
```

#### `config export`

Export the global configuration section (or the full application configuration), together with the
trusted certificates it references, to a ZIP archive.

```
omnisign config export <output-file> [options]
```

| Option               | Description                                                                                                                 |
|----------------------|-----------------------------------------------------------------------------------------------------------------------------|
| `<output-file>`      | **(Required)** Destination archive path (a ZIP, conventionally `.zip`)                                                      |
| `-f, --format <fmt>` | Format of the configuration inside the archive (`JSON`, `XML`, `YAML`). Inferred from the output extension, otherwise JSON. |
| `-a, --all`          | Export the full application configuration instead of only the global section.                                               |

**Examples:**

```shell
omnisign config export global.zip
omnisign config export global.zip --format YAML
omnisign config export backup.zip --all
```

#### `config import`

Import a global configuration section (or the full application configuration) from a ZIP archive or a
legacy plain configuration file, replacing the corresponding stored values.

```
omnisign config import <input-file> [options]
```

| Option               | Description                                                                                                                |
|----------------------|----------------------------------------------------------------------------------------------------------------------------|
| `<input-file>`       | **(Required)** Source file path: a ZIP archive or a legacy plain configuration file                                        |
| `-f, --format <fmt>` | Format of a legacy plain file (`JSON`, `XML`, `YAML`). Inferred from its extension when omitted; ignored for ZIP archives. |
| `-a, --all`          | Import as a full application configuration, replacing all sections.                                                        |

**Examples:**

```shell
omnisign config import global.zip
omnisign config import backup.zip --all
```

#### `config tl` — Manage custom trusted lists

Register custom ETSI Trusted List sources for signature validation.

| Subcommand                | Description                                                     |
|---------------------------|-----------------------------------------------------------------|
| `config tl add`           | Register a custom trusted list source (HTTPS URL or local file)             |
| `config tl list`          | List all registered custom trusted lists                                    |
| `config tl remove <name>` | Remove a registered custom trusted list                                     |
| `config tl refresh`       | Refresh the EU LOTL and custom trusted lists now (updates the shared cache) |
| `config tl build`         | Build a custom trusted list interactively or edit a draft                   |

**`config tl add` options:**

| Option                    | Description                                                                 |
|---------------------------|-----------------------------------------------------------------------------|
| `-n, --name <name>`       | **(Required)** Unique label for this trusted list                           |
| `-s, --source <url/path>` | **(Required)** HTTPS URL, `file:` URL or path of an existing TL XML file    |
| `--signing-cert <path>`   | PEM/DER certificate to verify the TL's XML signature (strongly recommended) |
| `-p, --profile <name>`    | Store in the given profile instead of the global config                     |

`config tl list` and `config tl remove` take `-p, --profile <name>` too, for the lists of that profile.

**`config tl build` subcommands:**

| Subcommand                                                           | Description                                                      |
|----------------------------------------------------------------------|------------------------------------------------------------------|
| `config tl build create <name>`                                      | Guided interactive wizard to build a complete trusted list draft |
| `config tl build list`                                               | List all stored TL builder drafts                                |
| `config tl build show <name>`                                        | Show the contents of an existing draft                           |
| `config tl build tsp add <draft> --name <tsp-name> [options]`        | Add a Trust Service Provider to a draft, or update one           |
| `config tl build tsp remove <draft> <tsp-name>`                      | Remove a TSP from a draft                                        |
| `config tl build service add <draft> <tsp-name> [options]`           | Add a trust service to a TSP in a draft                          |
| `config tl build service remove <draft> <tsp-name> <service-name>`   | Remove a service from a TSP                                      |
| `config tl build compile <draft>`                                    | Compile a draft to a TL XML and optionally register it           |
| `config tl build delete <draft>`                                     | Delete a draft                                                   |

`tsp add` also takes `--trade-name`, `--info-url`, `--street`, `--locality`, `--country`, `--state`,
`--postal-code` and `--electronic-address`. `service add` requires `--name`, `--type-id`, `--status`
and `--cert`: the service's name, its ETSI type and status URIs, and its PEM or DER certificate.
`compile` writes `<draft>.xml`, or the file `-o, --out` names, and `--register` registers it as a
custom trusted list, in the profile `-p, --profile` names where it is given.

#### `config trust` — Manage directly trusted certificates

Register individual CA or TSA certificates as trusted without requiring a full ETSI TS 119612
trusted list XML. Certificates are imported into the **app-managed trust store**, content-addressed
by their SHA-256 fingerprint and partitioned into a global scope plus one scope per profile; the
original file is no longer needed afterward. The fingerprint is the certificate's identity, so no
name is required.

| Subcommand                          | Description                                       |
|-------------------------------------|---------------------------------------------------|
| `config trust add`                  | Trust a certificate directly (no TL XML required) |
| `config trust list`                 | List all directly trusted certificates            |
| `config trust remove <fingerprint>` | Remove a directly trusted certificate             |

**`config trust add` options:**

| Option                 | Description                                                                                                                 |
|------------------------|-----------------------------------------------------------------------------------------------------------------------------|
| `-c, --cert <path>`    | **(Required)** Path to the PEM or DER certificate file                                                                      |
| `-t, --type <type>`    | Certificate type: `ANY` (both CA and TSA), `CA` (Certificate Authority), or `TSA` (Time Stamping Authority). Default: `ANY` |
| `-p, --profile <name>` | Store in the given profile instead of the global scope                                                                      |

`config trust list` prints each certificate's subject, type, expiry, and SHA-256 fingerprint.
`config trust remove` takes the **fingerprint** as a positional argument, as the list prints it, and accepts a
unique prefix, with or without its leading `sha256-`.
Both accept `-p, --profile <name>` to target a profile scope instead of the global one.

**Examples:**

```shell
# Trust a CA certificate globally
omnisign config trust add --cert /path/to/ca.pem

# Trust a TSA certificate for a specific profile
omnisign config trust add --cert tsa.der --type TSA --profile university

# List trusted certificates (shows fingerprints)
omnisign config trust list

# List trusted certificates from a profile
omnisign config trust list --profile university

# Remove a trusted certificate by fingerprint prefix
omnisign config trust remove sha256-a1b2c3d4
```

---

#### `config pkcs11` — Manage custom PKCS#11 middleware libraries

Register custom PKCS#11 middleware library paths for token discovery.
Libraries registered here are merged into token discovery alongside the OS-native
autodiscovery results and the built-in fallback candidate list.

| Subcommand                    | Description                                             |
|-------------------------------|---------------------------------------------------------|
| `config pkcs11 add`           | Register a custom PKCS#11 middleware library            |
| `config pkcs11 list`          | List all registered custom PKCS#11 middleware libraries |
| `config pkcs11 remove <name>` | Remove a registered PKCS#11 middleware library          |

**`config pkcs11 add` options:**

| Option                | Description                                                                            |
|-----------------------|----------------------------------------------------------------------------------------|
| `-n, --name <name>`   | **(Required)** Unique label for this library (used in `pkcs11 remove`)                 |
| `-p, --path <path>`   | **(Required)** Path to the PKCS#11 shared library (`.dll` / `.so` / `.dylib`), stored as an absolute path |
| `--protected-pin-pad` | The middleware collects the PIN on its own secure pin-pad; OmniSign asks for the PIN itself only when a token has no such pad |

**Examples:**

```shell
# Register a PKCS#11 library installed in a non-standard location
omnisign config pkcs11 add --name safenet --path /usr/lib/libeTPkcs11.so

# List registered libraries
omnisign config pkcs11 list

# Remove a registration
omnisign config pkcs11 remove safenet
```

---

### `diagnose` — Run diagnostic probes

Read-only diagnostic probes for troubleshooting and bug reports. These subcommands never modify
any state — they do not warm up the application, touch the keystore, or call `C_Login`.

#### `diagnose pkcs11`

Print a verbose, ground-truth PKCS#11 discovery report for the current host: the JVM environment,
candidate library paths grouped by discovery layer, connected PC/SC readers, per-candidate
subprocess probe outcomes with timings, and a no-login certificate enumeration. The report is
intentionally verbose so it can be copy-pasted into a bug report or compared across machines. So
that it can be posted publicly, it shows what could identify you or your card, such as certificate
subjects and serial numbers, token labels and serial numbers, and the names you gave libraries, as
placeholders such as `[subject 1]`; equal values share one. Your home folder becomes `~` in paths,
and your account name `[user]`.

```shell
omnisign diagnose pkcs11
```

| Option         | Description                                                               |
|----------------|---------------------------------------------------------------------------|
| `--unredacted` | Print the values shown as placeholders, for your own troubleshooting only |

---

### `schedule` — Manage the OS renewal scheduler

Controls the OS-level daily job that invokes `omnisign renew` automatically, and manages
the [RenewalJob](#schedule-job--manage-renewal-jobs) entries stored in the configuration.

#### `schedule install`

Register (or replace) the daily `omnisign renew` job with the OS scheduler
(systemd on Linux, launchd on macOS, Task Scheduler on Windows).

```
omnisign schedule install [options]
```

| Option              | Description                                                                                                                                                                                            |
|---------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `--cli-path <path>` | Path to the omnisign binary. Install refuses a file that does not exist or that you may not run. Auto-detected when omitted (may fail for `java -jar` invocations).                                    |
| `--hour <0-23>`     | Hour of day at which the job runs. Default: `2`                                                                                                                                                        |
| `--minute <0-59>`   | Minute at which the job runs. Default: `0`                                                                                                                                                             |
| `--log-file <path>` | Path to an append-only log file for renewal output. On Linux, install creates the file and its missing folders, and refuses a file it cannot write to, as every run would fail before OmniSign starts. |

A relative `--cli-path` or `--log-file` is read from the current directory and registered as an absolute path. A
value that install refuses ends the command with status 1 before anything is registered or stored, and an install
the OS scheduler refuses leaves a job that is already installed as it was.

#### `schedule uninstall`

Remove the daily `omnisign renew` OS job if it exists.

```shell
omnisign schedule uninstall
```

It says that the job was removed only when it was installed and is gone afterwards, and exits with
status 1 and the reason on stderr when the OS scheduler keeps the job or cannot be reached. While systemd
or launchd still has the job loaded, its files are left in place, as they are in a `su` or `sudo -u` shell
that cannot reach the account's systemd while it may still run the job.

#### `schedule status`

Show whether the daily `omnisign renew` OS job is currently registered. A job that you switched off,
with **Disable** in Task Scheduler, `launchctl disable` or `systemctl --user disable`, shows as
installed but switched off, and `omnisign schedule install` switches it on again.

```shell
omnisign schedule status
```

When the OS scheduler cannot be asked, the command says so on stderr, still summarises the last run,
and exits with status 1.

#### `schedule job` — Manage renewal jobs

Renewal jobs define which PDF files are monitored for archival timestamp expiry and
with which settings (TSA profile, buffer window, notification behavior).

| Subcommand                   | Description                      |
|------------------------------|----------------------------------|
| `schedule job add <name>`    | Add or replace a renewal job     |
| `schedule job list`          | List all configured renewal jobs |
| `schedule job remove <name>` | Remove a renewal job             |

**`schedule job add` options:**

| Option                  | Description                                                                                              |
|-------------------------|----------------------------------------------------------------------------------------------------------|
| `-g, --glob <pattern>`  | **(Required, repeatable)** Glob pattern matching PDF files to watch. A relative one is read from the current directory and stored as an absolute one |
| `-b, --buffer-days <n>` | Days before timestamp certificate expiry at which re-timestamping is triggered. Default: `90`            |
| `-B, --backups <n>`     | Timestamped pre-renewal `.bak` copies to keep per file, whichever job made them. No copy replaces a file that is already there. With `0` none is kept, though a renewal still copies the file beside it until the renewed one has been written. Default: `3` |
| `--profile <name>`      | Named configuration profile to use for TSA and revocation settings                                       |
| `--log-file <path>`     | Path to an append-only log file for this job's renewal output. A relative one is read from the current directory and stored as an absolute path |
| `--no-notify`           | Disable OS desktop notifications for this job (recommended for headless deployments)                     |
| `--no-promote`          | Leave documents without long-term validation material (B-B, B-T) as they are, reported as skipped by policy, unless an archival timestamp in them is due |

**Examples:**

```shell
# Add a renewal job that watches all PDFs under a directory
omnisign schedule job add thesis-archive \
  --glob "/home/user/docs/**/*.pdf" \
  --buffer-days 60 \
  --profile university

# Install the daily OS scheduler job
omnisign schedule install --hour 3 --log-file ~/.local/state/omnisign/renew.log

# Check scheduler status
omnisign schedule status
```

---

### Config Overrides

The following options are available on `validate`, `sign`, and `timestamp` to override
configuration for a single execution without modifying any stored settings. The first three set up
the signature `sign` makes, so only `sign` takes them: `timestamp`, whose target level is
`-l, --level`, and `validate` refuse them.
TSA credentials supplied here are held in memory only and are never written to disk.

| Option                                  | Description                                                              |
|-----------------------------------------|--------------------------------------------------------------------------|
| `-H, --hash-algorithm <alg>`            | Hash algorithm override (`sign` only)                                    |
| `-E, --encryption-algorithm <alg>`      | Encryption (signing key) algorithm override (`sign` only)                |
| `-L, --signature-level <level>`         | Signature level override (`sign` only)                                   |
| `--timestamp-url <url>`                 | TSA URL override                                                         |
| `--timestamp-username <user>`           | TSA HTTP Basic username override                                         |
| `--timestamp-password <pass>`           | TSA HTTP Basic password override (in-memory only); `-` prompts, or set `OMNISIGN_TIMESTAMP_PASSWORD` or `OMNISIGN_TIMESTAMP_PASSWORD_FILE` |
| `--timestamp-timeout <ms>`              | TSA request timeout override in milliseconds                             |
| `--timestamp-hash-algorithm <alg>`      | Override of the hash algorithm of the timestamp request                  |
| `--validation-policy <type>`            | Validation policy type override                                          |
| `--no-global-tls`                       | Exclude global trusted lists; use only profile-level TLs                 |
| `--disable-hash-algorithm <alg>`        | Disable a hash algorithm for this operation only. Repeatable.            |
| `--disable-encryption-algorithm <alg>`  | Disable an encryption algorithm for this operation only. Repeatable.     |

## Exit Codes

| Code | Meaning                                                                                                          |
|------|------------------------------------------------------------------------------------------------------------------|
| `0`  | Success; for `validate`, every signature is valid (`VALID`)                                                      |
| `1`  | Any failure — usage or argument error, configuration error, or an operational failure (signing, validation, extension). Details are printed to stderr |
| `2`  | `validate` only: a signature is not valid (`INVALID`)                                                            |
| `3`  | `validate` only: the result could not be determined (`INDETERMINATE`)                                            |
| `4`  | `validate` only: the document has no signatures (`NO_SIGNATURES`); document timestamps alone do not count        |

`validate` prints its report in full whatever the status, and `--json` uses the same codes.
