#!/usr/bin/env bash
# Creates the EdgeCam release key. Run it yourself; back up the result.
# Usage: tools/make-keystore.sh [--out PATH] [--alias NAME] [--write-properties]
# The password is asked twice. Tests set EDGECAM_KS_PASSWORD_FILE to a file holding it.
set -euo pipefail
die() { echo "make-keystore: $*" >&2; exit 2; }

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
out="$HOME/.edgecam/release.p12"; alias=edgecam; write=0
while [ $# -gt 0 ]; do
  case "$1" in
    --out) out="${2:?--out needs a path}"; shift 2 ;;
    --alias) alias="${2:?--alias needs a name}"; shift 2 ;;
    --write-properties) write=1; shift ;;
    *) die "unknown option $1" ;;
  esac
done
command -v keytool >/dev/null || die "keytool not found; run: source tools/env.sh"

# Resolve symlinks of the nearest existing parent before anything is created.
case "$out" in /*) ;; *) out="$PWD/$out" ;; esac
case "$out" in */../*|*/..) die "use a path without '..'" ;; esac
parent="$(dirname "$out")"; rest=""
while [ ! -d "$parent" ]; do rest="/$(basename "$parent")$rest"; parent="$(dirname "$parent")"; done
dir="$(cd "$parent" && pwd -P)$rest"; out="${dir%/}/$(basename "$out")"
# Compare without case: the default macOS filesystem ignores it.
lower() { printf '%s' "$1" | tr '[:upper:]' '[:lower:]'; }
case "$(lower "$out")" in "$(lower "$repo")"/*) die "refusing to put a key inside the repository: $out" ;; esac
[ ! -e "$out" ] || die "already exists, not overwriting: $out"
[ "$write" = 0 ] || [ ! -e "$repo/keystore.properties" ] || die "keystore.properties already exists, not overwriting"

warn() {
  echo "BACK UP this key and its password in two places off this machine."
  echo "Without them you cannot update an installed EdgeCam; it must be uninstalled first."
}
warn
umask 077
pw="$(mktemp)"; trap 'rm -f "$pw"' EXIT
if [ -n "${EDGECAM_KS_PASSWORD_FILE:-}" ]; then
  password="$(cat "$EDGECAM_KS_PASSWORD_FILE")"
else
  read -r -s -p "New key password (8 or more characters): " password; echo
  read -r -s -p "Again: " again; echo
  [ "$password" = "$again" ] || die "passwords differ"
fi
[ "${#password}" -ge 8 ] || die "the password needs at least 8 characters"
# keystore.properties treats a backslash as an escape and trims leading spaces.
case "$password" in *\\*|" "*|*" ") die "the password must not contain a backslash or start or end with a space" ;; esac
printf '%s' "$password" > "$pw"

[ -d "$dir" ] || { mkdir -p "$dir"; chmod 700 "$dir"; }
keytool -genkeypair -storetype PKCS12 -keystore "$out" -alias "$alias" -keyalg RSA -keysize 4096 \
  -validity 10000 -dname "CN=EdgeCam, O=Priyanshu" -storepass:file "$pw" -keypass:file "$pw"
chmod 600 "$out"
echo "Created $out (alias $alias)"
if [ "$write" = 1 ]; then
  echo "Writing keystore.properties with storeFile, storePassword, keyAlias and keyPassword (gitignored, mode 600)."
  printf 'storeFile=%s\nstorePassword=%s\nkeyAlias=%s\nkeyPassword=%s\n' "$out" "$password" "$alias" "$password" > "$repo/keystore.properties"
  chmod 600 "$repo/keystore.properties"
fi
warn
