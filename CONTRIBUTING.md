# Contributing to OmniSign

Thanks for your interest in contributing!

The full development guide — architecture, build tasks, testing patterns, coding conventions, and how
OmniSign uses the EU DSS library — lives on the documentation site:

**https://pizavo.github.io/omnisign/development/**

For the exhaustive, machine-readable map of the codebase, see [`AGENTS.md`](AGENTS.md).

## Prerequisites

- **JDK 25+** for everything.
- **JetBrains Runtime (JBR) 25** for the desktop app.
- Use `./gradlew` (or `gradlew.bat` on Windows); native access is already wired into the Gradle tasks.

## Before you open a pull request

Run the tests for the module you touched:

```
./gradlew :shared:jvmTest
./gradlew :cli:test
./gradlew :server:test
./gradlew :composeApp:jvmTest
./gradlew :shared:wasmJsBrowserTest
./gradlew :composeApp:wasmJsBrowserTest
```

The last two run the web app's specs, in `shared/src/wasmJsTest` and `composeApp/src/webTest`, which
none of the JVM tasks compiles: run them when you change the web client (`shared/src/wasmJsMain`,
`composeApp/src/webMain`) or common code it uses. They need Chrome or Chromium; with another
Chromium-based browser, such as Brave or Edge, set `CHROME_BIN` to its executable.

`./gradlew :konsistTest:test` checks the coding conventions of every module, and CI requires it to
pass.

## Commit messages — Conventional Commits (required)

Release notes are generated automatically from commit messages, so every commit **must** follow
[Conventional Commits](https://www.conventionalcommits.org):

```
type(scope): short summary
```

- **Shown in release notes:** `feat`, `fix`, `perf`, `revert`, and `build(deps)` under *Dependencies*.
- **Hidden from release notes** (still welcome): `docs`, `test`, `refactor`, `chore`, `build` with any other scope, `ci`, `style`.
- **Dependencies:** a change to a dependency the apps ship is `build(deps): ...`, and releases them as a patch; one only the tests use is `test(deps): ...`, which stays out of the notes.
- **Breaking changes:** append `!` (`feat(cli)!: ...`), which alone puts the commit under *Breaking Changes*, the first section of the notes. A `BREAKING CHANGE:` footer without the `!` does not. Add the footer as well when the subject does not say what breaks: the notes quote its text.
- **Scope** is optional, lowercase, naming the area you touched (`pkcs11`, `dss`, `cli`, etc.).

Two consequences of how the changelog works:

1. **Each commit shows up individually** in the notes (PRs are merged preserving their commits), so make one clean conventional commit per logical change rather than a single large one.
2. **Releases are per component** (CLI, desktop, server, web), and a commit is attributed to a component by the **files it changes**, not by its scope — anything touching `shared/` or `gradle/` appears in *every* component's notes. Keep each commit focused and confined to the module it belongs to.

## Pull requests

1. Branch off `main`.
2. Sign every commit, with a GPG or an SSH key that your GitHub account knows. GitHub then shows it as **Verified**. A PR that holds an unsigned commit cannot be merged, whatever CI and the review say, since a merge keeps the commits as they are. See [GitHub's guide to signing commits](https://docs.github.com/en/authentication/managing-commit-signature-verification).
3. Open a PR against `main`. CI (build and tests for the affected components) must pass, and the PR needs one approving review.
4. Keep PRs focused, and reference any related issue.

## Code style

Full rules live in the [coding conventions](https://pizavo.github.io/omnisign/development/conventions);
the load-bearing ones:

- **Errors:** return `OperationResult<T>` (Arrow `Either`) via `.left()` / `.right()`; don't throw for expected failures.
- **Dependency injection is Koin-only.**
- **KDoc on every class, interface, and function;** no inline `//` comments.
- **One top-level declaration per file,** named after it.
- **Prefer Kotlin APIs** (`kotlin.uuid.Uuid`, `kotlin.time.*`, `kotlin.io.path.*`) over Java equivalents; isolate Java/DSS bridging in `jvmMain`.
- Wrap credentials and PINs in **`Sensitive<T>`**.
