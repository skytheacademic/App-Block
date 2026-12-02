#!/usr/bin/env bash
# Shared by the tools/phone-config tests. Sourced. Fake data only: nothing here is a real phone's rules,
# and the snapshot marker / snapshot lines are assembled at run time so no committed file holds them.

set -u
TESTS="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$TESTS/../../.." && pwd)"
HOOKS="$REPO/.claude/hooks"
PASS=0; FAIL=0
SCRATCH="$(mktemp -d)"
trap 'rm -rf "$SCRATCH"' EXIT

ok()   { PASS=$((PASS + 1)); printf 'ok   %s\n' "$1"; }
bad()  { FAIL=$((FAIL + 1)); printf 'FAIL %s\n' "$1"; [ -n "${2:-}" ] && printf '%s\n' "$2" | sed 's/^/     | /' | head -n 40; }
check() { if eval "$2"; then ok "$1"; else bad "$1" "${3:-}"; fi; }
finish() { printf '%s: %d passed, %d failed\n' "$(basename "$0")" "$PASS" "$FAIL"; [ "$FAIL" -eq 0 ]; }

MK="APPBLOCK-PHONE-""CONFIG-SNAPSHOT"
TG="tar""get"   # so this file holds no snapshot-shaped line

# fake_snapshot <versionCode> <stored version> <reels window> [extra domain]
fake_snapshot() {
  printf '%s v1\n' "$MK"
  printf 'app.versionName=0.%s.0\napp.versionCode=%s\nbuild.rulesVersion=6\n' "$1" "$1"
  printf 'stored.version=%s\nexceptionWindowMinutes=60\n%s=1\n' "$2" "targets"
  printf '%s %s enabled=1 mode=schedule-only\n' "$TG" ig_reels_explore
  for d in MON TUE WED THU FRI SAT SUN; do printf '%s %s allowed %s %s\n' "$TG" ig_reels_explore "$d" "$3"; done
  printf 'domains=1\ndomain %s\n' "${4:-example.invalid}"
  printf 'blob=%s%s|%s|60|fake\n' "dura" "ble1" "$2"
}

# A bin dir, first on PATH in /c/... form, holding a fake adb. Refuses to go on if `adb` would
# resolve anywhere else: the real adb must never run from a test.
setup_fake_adb() {
  FAKEBIN="$SCRATCH/bin"; mkdir -p "$FAKEBIN"
  cat > "$FAKEBIN/adb" <<'EOF'
#!/usr/bin/env bash
# Fake adb for tests: the "phone" is the file $FAKE_PHONE.
[ "${FAKE_ADB_DOWN:-0}" = 1 ] && { echo "List of devices attached"; exit 0; }
case "$1" in
  devices) printf 'List of devices attached\nFAKE0001\tdevice\n' ;;
  get-state) echo device ;;
  shell) [ -n "${FAKE_ADB_LOG:-}" ] && echo "$*" >> "$FAKE_ADB_LOG"; echo "SERVICE com.appblock/.x pid=1"; sed 's/^/    /' "$FAKE_PHONE" ;;
  *) echo "fake adb: refusing '$*'" >&2; exit 9 ;;
esac
EOF
  chmod +x "$FAKEBIN/adb"
  cp "$FAKEBIN/adb" "$FAKEBIN/adb.exe"
  PATH="$(cd "$FAKEBIN" && pwd):$PATH"; export PATH
  hash -r
  case "$(command -v adb)" in "$(cd "$FAKEBIN" && pwd)/adb") ;; *) echo "ABORT: adb resolves to $(command -v adb), not the fake" >&2; exit 99 ;; esac
  export FAKE_PHONE="$SCRATCH/phone.txt"
  unset ANDROID_SERIAL
}

# A scratch Dropbox (never the real one).
setup_dropbox() {
  export APPBLOCK_DROPBOX="$SCRATCH/dropbox"; mkdir -p "$APPBLOCK_DROPBOX"
  case "$APPBLOCK_DROPBOX" in *"GSS Lab Dropbox"*) echo "ABORT: scratch dropbox is the real one" >&2; exit 99 ;; esac
}

# payload <command> [cwd]: a PreToolUse-style JSON payload (command JSON-escaped by hooklib).
payload() {
  . "$HOOKS/hooklib.sh"
  printf '{"session_id":"t","cwd":"%s","hook_event_name":"PreToolUse","tool_name":"Bash","tool_input":{"command":"%s","description":"x"}}' \
    "$(printf '%s' "${2:-$SCRATCH}" | json_escape)" "$(printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g' | awk 'BEGIN{ORS="\\n"} {print}' | sed 's/\\n$//')"
}
