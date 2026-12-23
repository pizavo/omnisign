#!/usr/bin/env bash
# Checks compute-release.sh against the real git-cliff: builds small repositories in a
# temporary directory, runs the script in each as a release of the CLI, and compares the
# release it works out with the expected one. It needs git-cliff on the PATH, but neither
# the network nor a token, and only reads the repository it belongs to.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Git finds the throwaway repositories alone, and a configuration of their own, so that no
# setting of the machine, such as the signing of commits, applies to them.
unset $(git rev-parse --local-env-vars)
export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL="$work/gitconfig" GIT_CEILING_DIRECTORIES="$work"
cat > "$GIT_CONFIG_GLOBAL" <<'EOF'
[user]
	name = Release check
	email = release-check@example.invalid
[init]
	defaultBranch = main
EOF

# The rules of the real cliff.toml, with a body that needs nothing from GitHub.
export GIT_CLIFF_OFFLINE=true
{
  cat <<'EOF'
[changelog]
header = ""
footer = ""
body = """
{% for commit in commits %}- {{ commit.message }}
{% endfor %}"""
trim = true

EOF
  awk '/^\[/ { rules = ($0 == "[git]") } rules' "$here/../../../cliff.toml"
} > "$work/cliff.toml"

mkdir "$work/temp"
cd "$work"
repo="$work/repo"
clock=1700000000
failures=0

# Starts the next group of cases in a new repository, named by $1.
repository() {
  echo "$1"
  rm -rf "$repo"
  git init -q "$repo"
}

# Runs git in the repository a minute after the last time, because git-cliff orders tags by
# the time of their commits.
later() {
  clock=$((clock + 60))
  GIT_AUTHOR_DATE="$clock +0000" GIT_COMMITTER_DATE="$clock +0000" git -C "$repo" "$@"
}

# Commits a change to the file $1 with the subject $2.
commit() {
  mkdir -p "$repo/$(dirname "$1")"
  echo "$clock" >> "$repo/$1"
  git -C "$repo" add -- "$1"
  later commit -q -m "$2"
}

# Tags the current commit as the release $1.
release() {
  git -C "$repo" tag "$1"
}

# Reports whether the case $1 gave $3 where $2 was expected.
compare() {
  if [ "$3" = "$2" ]; then
    echo "  ok: $1"
  else
    echo "  FAILED: $1"
    echo "    expected: $2"
    echo "    got:      $3"
    failures=$((failures + 1))
  fi
}

# Runs the script with the inputs after $2, such as PRERELEASE=true, and compares the tag it
# would release, `nothing`, or the error it stops with to $2. $1 names the case.
expect() {
  local name="$1" expected="$2" result tag version should_release prerelease
  shift 2
  : > "$work/output"
  if (cd "$repo" && env TAG_PREFIX=cli MODULE_PATH=cli RELEASE_AS= PRERELEASE=false \
    PRERELEASE_SUFFIX=pre GITHUB_TOKEN= GITHUB_WORKSPACE="$work" RUNNER_TEMP="$work/temp" \
    GITHUB_OUTPUT="$work/output" GITHUB_STEP_SUMMARY="$work/summary" "$@" \
    bash "$here/compute-release.sh") > "$work/log" 2>&1; then
    tag=$(sed -n 's/^tag=//p' "$work/output")
    version=$(sed -n 's/^version=//p' "$work/output")
    should_release=$(sed -n 's/^should_release=//p' "$work/output")
    prerelease=$(sed -n 's/^prerelease=//p' "$work/output")
    if [ "$should_release" != "true" ]; then
      result=nothing
    elif [ "$tag" != "cli/v$version" ]; then
      result="the tag $tag for the version $version"
    elif [ "$prerelease" = "true" ]; then
      result="$tag, a pre-release"
    else
      result="$tag"
    fi
  else
    result=$(sed -n 's/^::error:://p' "$work/log")
    [ -n "$result" ] || result="a failure: $(tail -n 3 "$work/log")"
  fi
  compare "$name" "$expected" "$result"
}

# Compares the notes the last case rendered, without their blank lines, with $1.
expect_notes() {
  compare "the notes of that release" "$1" "$(sed '/^$/d' "$repo/release-notes.md")"
}

repository "The last tag is on a commit that changes none of the app's files"
commit cli/a "fix: a first fix"
release cli/v1.21.1
commit cli/a "feat: a feature"
commit server/Dockerfile "fix(server): a fix of the image"
release cli/v1.22.0
release server/v2.0.0
expect "nothing after it" nothing
expect "no pre-release after it" nothing PRERELEASE=true
commit docs/guide.mdx "docs: a guide"
commit server/a "feat(server): a feature of another app"
commit shared/src/wasmJsMain/a "feat: a feature the app does not ship"
commit cli/a "refactor: a change the notes leave out"
expect "only changes that are not the app's or not in its notes" nothing
commit cli/a "fix: a second fix"
expect "a fix" cli/v1.22.1
expect_notes "- a second fix"
expect "a pre-release with a fix" "cli/v1.22.1-pre.1, a pre-release" PRERELEASE=true
commit shared/a "feat(web): a feature in shared code"
expect "a feature" cli/v1.23.0
commit cli/a "feat!: a breaking change"
expect "a breaking change" cli/v2.0.0

repository "The last tag is on a commit that changes the app's files"
commit cli/a "feat: a feature"
release cli/v1.9.0
commit cli/a "fix: a first fix"
release cli/v1.10.0
expect "nothing after it" nothing
commit cli/a "fix: a second fix"
expect "a fix" cli/v1.10.1
expect_notes "- a second fix"

repository "The app has no tag yet"
commit docs/guide.mdx "docs: a guide"
release server/v1.0.0
expect "nothing to release" nothing
commit cli/a "feat: a feature"
expect "a feature" cli/v0.1.0
expect "a pre-release" "cli/v0.1.0-rc.1, a pre-release" PRERELEASE=true PRERELEASE_SUFFIX=rc

repository "A pre-release series"
commit cli/a "feat: a feature"
release cli/v1.1.1
commit cli/a "fix: a first fix"
expect "its start" "cli/v1.1.2-pre.1, a pre-release" PRERELEASE=true
commit docs/guide.mdx "docs: a guide"
release cli/v1.1.2-pre.1
expect "no second one without new commits" nothing PRERELEASE=true
expect "its end without new commits" cli/v1.1.2
expect_notes "- a first fix"
commit cli/a "fix: a second fix"
expect "the second one" "cli/v1.1.2-pre.2, a pre-release" PRERELEASE=true
expect_notes "- a second fix"
expect "another suffix" "cli/v1.1.2-rc.1, a pre-release" PRERELEASE=true PRERELEASE_SUFFIX=rc
expect "its end with a new commit" cli/v1.1.2
commit cli/a "feat: a second feature"
expect "a feature raises the next one" "cli/v1.2.0-pre.1, a pre-release" PRERELEASE=true
expect "a feature raises its end" cli/v1.2.0
release cli/v1.2.0-pre.1
release cli/v1.2.0
expect "nothing after its end, tagged on the same commit" nothing
commit cli/a "fix: a third fix"
expect "a fix after its end" cli/v1.2.1

repository "A pre-release series for a version chosen by hand"
commit cli/a "feat: a feature"
release cli/v2.0.0-rc.1
expect "its end, with no stable release before it" cli/v2.0.0
commit cli/a "fix: a fix"
expect "the next one, with no stable release before it" "cli/v2.0.0-rc.2, a pre-release" \
  PRERELEASE=true PRERELEASE_SUFFIX=rc

repository "A pre-release series above the version its commits call for"
commit cli/a "feat: a feature"
release cli/v1.0.0
commit cli/a "fix: a first fix"
release cli/v2.0.0-rc.1
commit cli/a "fix: a second fix"
expect "the next one" "cli/v2.0.0-rc.2, a pre-release" PRERELEASE=true PRERELEASE_SUFFIX=rc
expect "its end" cli/v2.0.0
expect_notes $'- a second fix\n- a first fix'

repository "A version chosen by hand"
commit cli/a "feat: a feature"
release cli/v1.0.0
expect "a stable one" cli/v3.0.0 RELEASE_AS=3.0.0
expect "a pre-release" "cli/v3.0.0-rc.1, a pre-release" RELEASE_AS=v3.0.0-rc.1
expect "one that is released" \
  "cli/v1.0.0 has already been released; release a version that has not been." RELEASE_AS=1.0.0
expect "one in another form" \
  "The version to release must look like 1.2.3 or 1.2.3-rc.1; check release_as." RELEASE_AS=3.0

repository "Another branch has a release of its own"
commit cli/a "feat: a feature"
release cli/v1.22.0
git -C "$repo" switch -q -c hotfix
commit cli/b "fix: a fix for the last release"
release cli/v1.22.1
git -C "$repo" switch -q main
expect "nothing on this one" nothing
commit cli/a "fix: a fix"
expect "a fix gets the version of the other one" \
  "cli/v1.22.1 has already been released; release a version that has not been."
commit cli/a "feat: a second feature"
expect "a feature" cli/v1.23.0
release cli/v1.23.0
later merge -q --no-ff -m "Merge branch 'hotfix'" hotfix
expect "the other one, merged after a higher release" cli/v1.23.1

repository "Nothing from a commit or a tag is expanded"
commit cli/a "feat: a feature"
release cli/v1.0.0
release 'cli/v9.0.0$(touch${IFS}expanded)'
commit cli/a 'fix: $(touch expanded) `touch expanded`; touch expanded'
expect "a subject and a tag with shell code" cli/v1.0.1
expect_notes '- $(touch expanded) `touch expanded`; touch expanded'
compare "the files it left" "" "$(cd "$repo" && ls -d expanded 2>/dev/null || true)"

echo
if [ "$failures" -gt 0 ]; then
  echo "$failures of the cases failed."
  exit 1
fi
echo "All cases passed."
