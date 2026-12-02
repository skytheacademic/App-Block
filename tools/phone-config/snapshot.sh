#!/usr/bin/env bash
# Read the phone's App-Block rules over adb and log them to the Dropbox project folder.
#
#   bash tools/phone-config/snapshot.sh            # writes <Dropbox>/phone-config/YYYY-MM-DD_HHMM.txt + latest.txt
#   bash tools/phone-config/snapshot.sh --print    # prints the snapshot, writes nothing
#
# Read-only on the phone: one `dumpsys` call, which runs the app's Service.dump() — that prints the
# stored rules and changes nothing (engine/ConfigSnapshot.kt, AppBlockerAccessibilityService.dump).
#
# NEVER writes inside a git work tree: a snapshot holds the owner's real hours and the private
# blocklist, and the code repo is public. The Dropbox folder comes from $APPBLOCK_DROPBOX, else the
# first existing candidate below.
#
# Exit codes:
#   0  ok (path of the file written on stdout; with --print, the snapshot itself)
#   2  phone unreachable (no adb, no device, unauthorized, more than one device without ANDROID_SERIAL)
#   3  marker missing (App-Block not installed, accessibility service not running, or a build older
#      than 0.15.0 with no config dump)
#   4  no safe place to write (Dropbox folder not found, or it is inside a git work tree)
#   5  usage error
#
# Plain bash + adb + coreutils (Git Bash on Windows). No jq, no python.

set -u
. "$(dirname "$0")/lib.sh"
COMPONENT="com.appblock/.service.AppBlockerAccessibilityService"
ADB_TIMEOUT="${APPBLOCK_ADB_TIMEOUT:-15}"

print_only=0
case "${1:-}" in
  --print) print_only=1 ;;
  "") ;;
  -h|--help) sed -n '2,25p' "$0"; exit 0 ;;
  *) echo "usage: snapshot.sh [--print]" >&2; exit 5 ;;
esac

die() { echo "snapshot.sh: $2" >&2; exit "$1"; }

# ---- adb ----
find_adb() {
  if command -v adb >/dev/null 2>&1; then command -v adb; return; fi
  local c
  for c in "${ANDROID_HOME:-}/platform-tools/adb" "${ANDROID_SDK_ROOT:-}/platform-tools/adb" \
           "${LOCALAPPDATA:-}/Android/Sdk/platform-tools/adb.exe" "$HOME/AppData/Local/Android/Sdk/platform-tools/adb.exe"; do
    [ -x "$c" ] && { echo "$c"; return; }
  done
}
ADB="$(find_adb)"
[ -n "$ADB" ] || die 2 "phone unreachable: adb not found"

# One device, ready. `get-state` alone answers "device" for whichever one it picks when several are
# attached, so count them: with two, the snapshot could silently be some other phone's.
if [ -z "${ANDROID_SERIAL:-}" ]; then
  devices="$(timeout "$ADB_TIMEOUT" "$ADB" devices 2>/dev/null | tr -d '\r' | awk 'NR>1 && $2=="device"{print $1}')"
  count="$(printf '%s' "$devices" | grep -c . || true)"
  [ "$count" -eq 0 ] && die 2 "phone unreachable: no adb device in state 'device' (wireless adb may need re-pairing)"
  [ "$count" -gt 1 ] && die 2 "phone unreachable: $count adb devices attached; set ANDROID_SERIAL to pick one"
fi
state="$(timeout "$ADB_TIMEOUT" "$ADB" get-state 2>/dev/null | tr -d '\r')"
[ "$state" = "device" ] || die 2 "phone unreachable: adb state '${state:-none}'"

# ---- read ----
raw="$(timeout "$ADB_TIMEOUT" "$ADB" shell dumpsys activity service "$COMPONENT" config 2>/dev/null)"
rc=$?
raw="$(printf '%s\n' "$raw" | tr -d '\r')"
[ $rc -eq 124 ] && die 2 "phone unreachable: dumpsys timed out after ${ADB_TIMEOUT}s"

# ActivityManager indents the service's output; keep from the marker line to the blob line, with the
# marker's own indentation stripped from each line.
snap="$(printf '%s\n' "$raw" | awk -v m="$MARKER" '
  !on { i = index($0, m); if (i > 0) { on = 1; pad = i - 1 } }
  on  { print substr($0, pad + 1); if (substr($0, pad + 1) ~ /^blob=/) exit }
')"
# Exactly one snapshot: one marker in the whole dump, one blob= line, and it is the last line.
[ "$(printf '%s\n' "$raw" | grep -c -F "$MARKER")" -eq 1 ] || die 3 "marker missing or repeated: expected exactly one config snapshot in the dump"
[ "$(printf '%s\n' "$snap" | grep -c '^blob=')" -eq 1 ] || die 3 "marker missing: snapshot has no blob line"
first="$(printf '%s\n' "$snap" | head -n 1)"
last="$(printf '%s\n' "$snap" | tail -n 1)"
case "$first" in
  "$MARKER v"*) ;;
  *) die 3 "marker missing: no config snapshot in the dump (App-Block >= 0.15.0 installed and its accessibility service on?)" ;;
esac
case "$last" in
  blob=*) ;;
  *) die 3 "marker missing: snapshot truncated (no blob line)" ;;
esac

if [ "$print_only" -eq 1 ]; then printf '%s\n' "$snap"; exit 0; fi

# ---- where to write ----
tmp="$(mktemp)"
printf '%s\n' "$snap" > "$tmp"
save_snapshot "$tmp"
rc=$?
rm -f "$tmp"
exit $rc
