#!/usr/bin/env bash
# Builds, checks and optionally publishes the release in version.properties.
# Usage: tools/release.sh [--publish]
#   (none)     test, build and audit; the APK lands in dist/
#   --publish  also tag v<version> and create the GitHub release (needs the release key and a pushed main)
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
die() { echo "release: $*" >&2; exit 2; }
publish=0
case "${1:-}" in "") ;; --publish) publish=1 ;; *) die "unknown option $1" ;; esac

version="$(sed -n 's/^VERSION_NAME=//p' version.properties)"; tag="v$version"
[ -z "$(git status --porcelain --untracked-files=no)" ] || die "uncommitted changes"
[ -z "$(git tag -l "$tag")" ] || die "tag exists: $tag. Run tools/bump_version.py first"
notes="$(PYTHONPATH=tools python3 -c 'import sys; from edgecam_tools.release import changelog_section as c; print(c(open("CHANGELOG.md", encoding="utf-8").read(), sys.argv[1]))' "$version")"
[ -n "$notes" ] || die "CHANGELOG.md has no notes for $version"
if [ "$publish" = 1 ]; then
  [ "$(git branch --show-current)" = main ] || die "publish from main"
  git fetch -q --tags origin
  [ "$(git rev-parse HEAD)" = "$(git rev-parse origin/main)" ] || die "main differs from origin/main; push first"
  [ -z "$(git tag -l "$tag")" ] || die "tag exists on GitHub: $tag"
fi
[ -z "${EDGECAM_RELEASE_DRYRUN:-}" ] || { echo "would build $tag (publish=$publish)"; exit 0; }

source tools/env.sh
status="$(./gradlew -q :app:signingStatus)"; echo "$status"
signed=0; case "$status" in *SIGNING=release*) signed=1 ;; esac
[ "$publish" = 0 ] || [ "$signed" = 1 ] || die "no release key. Run tools/make-keystore.sh --write-properties, then back it up"

python tools/check_no_secrets.py
python tools/check_jni_keep.py
logs="$(mktemp -d)"; echo "Test logs: $logs"
# The three suites are independent. Gradle builds the host library itself, so the C++ suite follows it.
( ./gradlew --parallel test >"$logs/gradle.log" 2>&1 && cd pipeline && cmake --preset host >"$logs/native.log" 2>&1 &&
  cmake --build --preset host >>"$logs/native.log" 2>&1 && ctest --preset host -L unit -j4 >>"$logs/native.log" 2>&1 ) & jvm=$!
# The calibration tests take most of the Python time, so they run beside the rest.
EDGECAM_SKIP_GRADLE=1 python -m pytest tools/tests -q --ignore=tools/tests/test_calibrate.py >"$logs/python.log" 2>&1 & py=$!
python -m pytest tools/tests/test_calibrate.py -q >"$logs/calibrate.log" 2>&1 & cal=$!
failed=0; for pid in $jvm $py $cal; do wait "$pid" || failed=1; done
[ "$failed" = 0 ] || { tail -n 15 "$logs"/*.log; die "tests failed"; }
grep -h -E "passed|tests passed" "$logs/python.log" "$logs/calibrate.log" "$logs/native.log"

./gradlew :app:assembleRelease >"$logs/release.log" 2>&1 || { tail -n 30 "$logs/release.log"; die "build failed"; }
if [ "$signed" = 1 ]; then apk="dist/edgecam-$version-release.apk"; python tools/apk_audit.py "$apk" --expect-signed
else apk="dist/edgecam-$version-debugsigned.apk"; python tools/apk_audit.py "$apk"; fi
( cd dist && shasum -a 256 -c SHA256SUMS )
[ -z "$(git status --porcelain --untracked-files=no)" ] || die "the build changed tracked files"

if [ "$publish" = 1 ]; then
  git tag -a "$tag" -m "EdgeCam $version"
  git push origin "refs/tags/$tag"
  printf '%s\n' "$notes" | gh release create "$tag" "$apk" dist/SHA256SUMS dist/mapping.txt \
    --verify-tag --title "EdgeCam $version" --notes-file -
else
  echo "Built $apk. Publish with: tools/release.sh --publish"
fi
