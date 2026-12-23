#!/usr/bin/env bash
# Works out the next version of an app and renders its release notes with git-cliff, for
# the repository in the current directory. action.yml runs it with the action's inputs as
# TAG_PREFIX, MODULE_PATH, RELEASE_AS, PRERELEASE, PRERELEASE_SUFFIX and GITHUB_TOKEN. It
# writes release-notes.md, the action's outputs to GITHUB_OUTPUT and a preview to
# GITHUB_STEP_SUMMARY, and creates no tag. compute-release-test.sh checks it.
set -euo pipefail

# "This component + the shared core + build infra". The root build files
# are spelled out instead of '*.gradle.kts' because git-cliff's globs let
# `*` cross `/`: the bare pattern also matched cli/build.gradle.kts and
# composeApp/build.gradle.kts, so one module's build tweak surfaced in
# all four components' notes. detect-changes pins the same root-only
# intent with `:(glob)*.gradle.kts`; module build files stay covered by
# the module's own include path.
cliff_args=(
  --include-path "${MODULE_PATH}/**"
  --include-path 'shared/**'
  --include-path 'gradle/**'
  --include-path 'build.gradle.kts'
  --include-path 'settings.gradle.kts'
  --include-path 'gradle.properties'
)

# Root files the artifacts carry: every component bundles the licence and
# notice files, the CLI's and the desktop app's installers carry their icons,
# and the web bundle the npm packages its lockfile pins.
cliff_args+=(
  --include-path 'LICENSE.md'
  --include-path 'NOTICE.md'
  --include-path 'THIRD-PARTY.md'
  --include-path 'licenses/**'
)
case "$TAG_PREFIX" in
  cli)
    cliff_args+=(--include-path 'assets/icons/omnisign-logo-cli.*')
    ;;
  desktop)
    cliff_args+=(--include-path 'assets/icons/omnisign-logo.*' --include-path 'assets/icons/omnisign-logo-512.png')
    ;;
  web)
    cliff_args+=(--include-path 'kotlin-js-store/**')
    ;;
esac

# Tests never ship, so a test-only change is not release news.
cliff_args+=(
  --exclude-path 'shared/src/commonTest/**'
  --exclude-path 'shared/src/jvmTest/**'
  --exclude-path 'shared/src/wasmJsTest/**'
)
if [ "$MODULE_PATH" = "composeApp" ]; then
  cliff_args+=(
    --exclude-path 'composeApp/src/commonTest/**'
    --exclude-path 'composeApp/src/jvmTest/**'
    --exclude-path 'composeApp/src/webTest/**'
  )
else
  cliff_args+=(--exclude-path "${MODULE_PATH}/src/test/**")
fi

# Each component compiles only some of the shared source sets; a change
# confined to the others cannot reach it. Desktop and web share the
# composeApp module, so they are split the same way.
case "$TAG_PREFIX" in
  web)
    cliff_args+=(--exclude-path 'shared/src/jvmMain/**' --exclude-path 'composeApp/src/jvmMain/**')
    ;;
  desktop)
    cliff_args+=(--exclude-path 'shared/src/wasmJsMain/**' --exclude-path 'composeApp/src/webMain/**')
    ;;
  *)
    cliff_args+=(--exclude-path 'shared/src/wasmJsMain/**')
    ;;
esac

# Paths alone cannot separate desktop from web (one module, shared
# commonMain), nor tell a shared-touching desktop feature from a real
# cross-cutting one. Resolve the config's __FOREIGN_SCOPES__ placeholder
# with the other three components' scopes so those commits are folded
# into the collapsed Other Changes section.
case "$TAG_PREFIX" in
  cli)     foreign='desktop|web|server' ;;
  server)  foreign='desktop|web|cli' ;;
  desktop) foreign='web|cli|server' ;;
  web)     foreign='desktop|cli|server' ;;
  *)       foreign='__none__' ;;
esac
cliff_config="${RUNNER_TEMP:-.}/cliff-${TAG_PREFIX}.toml"
sed "s/__FOREIGN_SCOPES__/${foreign}/" "${GITHUB_WORKSPACE:-.}/cliff.toml" > "$cliff_config"
cliff_args+=(--config "$cliff_config")

pattern="${TAG_PREFIX}/v.*"
# Stable-only pattern (anchored): matches x.y.z but not x.y.z-<pre>, so the
# notes of a stable release start at the last stable tag.
stable_pattern="${TAG_PREFIX}/v[0-9]+\.[0-9]+\.[0-9]+$"

# Highest of two bare x.y.z cores (blank-safe).
core_max() { printf '%s\n%s\n' "$1" "$2" | grep -E '^[0-9]+\.[0-9]+\.[0-9]+$' | sort -V | tail -n1; }

# A version a release may carry: x.y.z, with at most a pre-release
# identifier. Matched with [[ =~ ]] rather than grep, which would pass a
# value whose first line alone matches.
semver='^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$'

# The app's last release and its last stable one: the highest versions among
# the tags of its series that are ancestors of HEAD. Git finds them, because
# git-cliff sees a tag only on a commit the paths above let through, so it
# misses a release whose tag sits on a commit to the docs, say, and bumps
# from an older one. versionsort.suffix='-' sorts any pre-release (x.y.z-<id>)
# below its stable x.y.z, matching SemVer precedence; the plain -v:refname
# sort gets that backwards.
latest=''
last_stable=''
series=$(git -c versionsort.suffix='-' tag --merged HEAD --list "${TAG_PREFIX}/v*" --sort=-v:refname)
while IFS= read -r candidate; do
  candidate_version="${candidate#"${TAG_PREFIX}/v"}"
  [[ "$candidate_version" =~ $semver ]] || continue
  [ -n "$latest" ] || latest="$candidate"
  if [[ "$candidate_version" != *-* ]]; then
    last_stable="$candidate"
    break
  fi
done <<< "$series"

# Runs git-cliff over the app's commits since the tag $1, or over all of them
# when it is empty, and prints the ids of those the notes would list. The
# range goes first, because --include-path and --exclude-path take every
# argument up to the next option. Offline, because neither the ids nor the
# version need anything from GitHub's API.
cliff_since() {
  local range=()
  if [ -n "$1" ]; then
    range=("$(git rev-parse --verify "refs/tags/$1^{commit}")..HEAD")
  fi
  shift
  git cliff "${range[@]}" "${cliff_args[@]}" --offline --strip all \
    --body '{% for commit in commits %}{{ commit.id }} {% endfor %}' "$@"
}

if [ -n "$RELEASE_AS" ]; then
  version="${RELEASE_AS#v}"
  tag="${TAG_PREFIX}/v${version}"
  should_release=true
else
  unreleased=$(cliff_since "$latest")
  if [ -n "$unreleased" ]; then has_changes=true; else has_changes=false; fi

  # Target stable core = the release the next tag lands on: the higher of
  # the last release's core (which keeps a running pre-series on its core)
  # and the bump from the last stable over every commit since (so a feature
  # landing mid-series grows the target). Shared by both paths so a stable
  # finalize lands on the right number no matter how the series got there,
  # and a pre never compounds a previous suffix.
  if [ -z "$latest" ]; then
    target='0.1.0'
  else
    core_latest="${latest#"${TAG_PREFIX}/v"}"
    core_latest="${core_latest%%-*}"
    core_stable="${last_stable#"${TAG_PREFIX}/v"}"

    since_stable=''
    if [ -n "$last_stable" ]; then since_stable=$(cliff_since "$last_stable"); fi
    if [ -n "$since_stable" ]; then
      # git-cliff bumps from the last tag it sees and fails on a version its
      # tag pattern does not match. So the pattern names the last stable
      # version and the three that can follow it, and tags of those three,
      # which only another branch can hold, are ignored: the last stable tag
      # is the only one it sees.
      IFS=. read -r major minor patch <<< "$core_stable"
      following="$((major + 1))\.0\.0|${major}\.$((minor + 1))\.0|${major}\.${minor}\.$((patch + 1))"
      bumped=$(cliff_since "$last_stable" --bumped-version \
        --tag-pattern "^${TAG_PREFIX}/v(${core_stable//./\\.}|${following})\$" \
        --ignore-tags "^${TAG_PREFIX}/v(${following})\$")
      core_stable="${bumped#"${TAG_PREFIX}/v"}"
      if ! [[ "$core_stable" =~ ^(${following})$ ]]; then
        echo "::error::git-cliff worked out no version that follows ${last_stable}."
        exit 1
      fi
    fi
    target=$(core_max "$core_latest" "$core_stable")
  fi

  if [ "$PRERELEASE" = "true" ]; then
    suffix=$(printf '%s' "$PRERELEASE_SUFFIX" | tr -cd 'A-Za-z0-9-')
    [ -z "$suffix" ] && suffix=pre
    # Counter = one past the highest existing <target>-<suffix>[.N] (a
    # bare suffix counts as 0), always numbered from .1, so the series
    # runs <suffix>.1, <suffix>.2 and so on for a fresh target too.
    maxk=0
    for t in $(git tag --list "${TAG_PREFIX}/v${target}-${suffix}" "${TAG_PREFIX}/v${target}-${suffix}.*"); do
      rest="${t#"${TAG_PREFIX}/v${target}-${suffix}"}"
      if [ -z "$rest" ]; then k=0; else k="${rest#.}"; fi
      case "$k" in ''|*[!0-9]*) k=0 ;; esac
      [ "$k" -gt "$maxk" ] && maxk="$k"
    done
    version="${target}-${suffix}.$((maxk + 1))"
    tag="${TAG_PREFIX}/v${version}"
    should_release=$has_changes
  else
    # Stable path: release the target core, dropping any pre identifier.
    version="$target"
    tag="${TAG_PREFIX}/v${target}"
    # Finalizing a pre-release to stable is a release even without new commits.
    if [ "$has_changes" = "true" ] || [ "$latest" != "$last_stable" ]; then
      should_release=true
    else
      should_release=false
    fi
  fi
fi

# The workflows build the tag, the file names and the image tags from the
# version, so a release goes ahead only with a well-formed version, and
# never onto a tag that already exists: the images and files would go out
# for a version already published before the release step failed on its
# immutable release.
if [ "$should_release" = "true" ]; then
  if ! [[ "$version" =~ $semver ]]; then
    echo "::error::The version to release must look like 1.2.3 or 1.2.3-rc.1; check release_as."
    exit 1
  fi
  if git rev-parse -q --verify "refs/tags/${tag}" >/dev/null; then
    echo "::error::${tag} has already been released; release a version that has not been."
    exit 1
  fi
fi

# A pre-release when explicitly requested or when the version carries any
# pre-release identifier.
is_prerelease=false
if [ "$PRERELEASE" = "true" ] || printf '%s' "$version" | grep -q '-'; then
  is_prerelease=true
fi

# Only render notes when actually releasing; label them with the resolved tag.
# A stable release lists everything since the last stable tag, so finalizing
# a pre-release series covers the whole series rather than only the commits
# since its last pre-release, which may be none. A pre-release lists the
# commits since the latest tag of either kind.
notes_pattern="$pattern"
[ "$is_prerelease" = "true" ] || notes_pattern="$stable_pattern"
: > release-notes.md
if [ "$should_release" = "true" ]; then
  git cliff --tag-pattern "$notes_pattern" "${cliff_args[@]}" --unreleased --tag "$tag" -o release-notes.md
fi

echo "tag=$tag" >> "$GITHUB_OUTPUT"
echo "version=$version" >> "$GITHUB_OUTPUT"
echo "should_release=$should_release" >> "$GITHUB_OUTPUT"
echo "prerelease=$is_prerelease" >> "$GITHUB_OUTPUT"
if [ "$should_release" != "true" ]; then
  echo "::notice::No unreleased ${TAG_PREFIX} changes since ${latest:-<none>} — nothing to release."
fi
pre_label=""; [ "$is_prerelease" = "true" ] && pre_label=" (pre-release)"
{
  echo "## ${TAG_PREFIX} release preview"
  echo "- previous: \`${latest:-<none>}\`"
  echo "- next: \`${tag:-<none>}\`${pre_label}"
  echo ""
  cat release-notes.md
} >> "$GITHUB_STEP_SUMMARY"
