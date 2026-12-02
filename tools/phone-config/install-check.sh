#!/usr/bin/env bash
# The phone-config check behind the install hooks (.claude/hooks/guard-apk-install.sh and
# post-install-check.sh). Prints a short plain-text summary on stdout; always exits 0 — the hooks
# decide nothing from the exit code, and every failure is spelled "NOT CHECKED" in the text.
#
#   install-check.sh pre  "<install command>"   # before: fresh snapshot, drift, prediction
#   install-check.sh post "<install command>"   # after: re-snapshot, compare with the prediction
#
# Read-only on the phone (snapshot.sh). Writes only to <Dropbox>/phone-config/ (snapshots, and
# .pending-install between pre and post). Never inside a git work tree.

set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
. "$HERE/lib.sh"
phase="${1:-}"
cmd="${2:-}"
GRADLE_TIMEOUT="${APPBLOCK_PREDICT_TIMEOUT:-200}"
POST_WAIT="${APPBLOCK_POST_WAIT:-30}"

tmpd="$(mktemp -d)"
trap 'rm -rf "$tmpd"' EXIT

say() { printf '%s\n' "$*"; }

# Which package does this command install? debug / debugFast builds are separate packages
# (com.appblock.debug / com.appblock.fast) and never touch com.appblock's stored rules.
other_package() {
  printf '%s' "$cmd" | grep -Eiq 'install(Debug|DebugFast)\b|app-debug[^ ]*\.apk|app-debugFast[^ ]*\.apk|-fast[^ ]*\.apk|debugFast'
}

blob_of() { grep -m1 '^blob=' "$1" 2>/dev/null | sed 's/^blob=//'; }
stored_version_of() { grep -m1 '^stored.version=' "$1" 2>/dev/null | sed 's/^stored.version=//'; }

# Snapshot into $1; prints why on failure.
snap() {
  local out err rc
  err="$tmpd/snap.err"
  bash "$HERE/snapshot.sh" --print > "$1" 2> "$err"
  rc=$?
  if [ $rc -ne 0 ]; then
    case $rc in
      2) say "NOT CHECKED: phone unreachable ($(head -c 160 "$err"))" ;;
      3) say "NOT CHECKED: config marker missing ($(head -c 160 "$err"))" ;;
      *) say "NOT CHECKED: snapshot failed, exit $rc ($(head -c 160 "$err"))" ;;
    esac
    return 1
  fi
}

# Drift between two snapshots, ignoring nothing: the lines that differ, at most 8.
drift() {
  local d
  d="$(diff "$1" "$2" | grep -E '^[<>] ' | grep -v '^[<>] blob=' | sed 's/^< /  was: /; s/^> /  now: /')"
  if [ -z "$d" ]; then say "drift since last reading: none"; return; fi
  say "drift since last reading: $(printf '%s\n' "$d" | grep -c .) line(s)"
  printf '%s\n' "$d" | head -n 8
}

pre() {
  local out prev fresh saved pred apk
  out="$(phone_config_dir 2>&1)" || { say "NOT CHECKED: $out"; return; }
  prev="$tmpd/prev.txt"; fresh="$tmpd/fresh.txt"
  [ -f "$out/latest.txt" ] && cp "$out/latest.txt" "$prev"
  rm -f "$out/.pending-install"

  snap "$fresh" || return
  saved="$(save_snapshot "$fresh" 2>&1)" || { say "NOT CHECKED: $saved"; return; }
  say "phone now: $(grep -m1 '^app.versionName=' "$fresh" | sed 's/.*=//') ($(grep -m1 '^app.versionCode=' "$fresh" | sed 's/.*=//')), stored rules v$(stored_version_of "$fresh"); logged $(basename "$saved")"
  if [ -f "$prev" ]; then drift "$prev" "$fresh"; else say "drift since last reading: no earlier reading"; fi

  if other_package; then
    say "prediction: this installs a debug/debugFast build, a separate package beside com.appblock; com.appblock's rules are not touched"
    return
  fi

  apk="$(printf '%s' "$cmd" | grep -Eo '[^ "'"'"']+\.apk' | head -n 1)"
  [ -n "$apk" ] && say "apk: $apk (prediction is from source at $(git -C "$REPO" rev-parse --abbrev-ref HEAD 2>/dev/null)@$(git -C "$REPO" rev-parse --short HEAD 2>/dev/null); make sure the APK was built from it)"

  pred="$tmpd/pred.txt"
  ( cd "$REPO" && timeout "$GRADLE_TIMEOUT" ./gradlew -q :app:predictInstall -Psnapshot="$fresh" -PpredictOut="$tmpd/report.txt" ) > "$pred" 2>"$tmpd/gradle.err"
  local rc=$?
  if [ $rc -ne 0 ] || ! grep -q '^verdict=' "$pred"; then
    [ $rc -eq 124 ] && say "NOT CHECKED: prediction timed out after ${GRADLE_TIMEOUT}s" \
                   || say "NOT CHECKED: prediction failed (gradle exit $rc: $(grep -m1 -E 'wrong|rror' "$tmpd/gradle.err" | head -c 160))"
    return
  fi
  say "prediction (release, com.appblock):"
  grep -v -e '^predicted.blob=' -e '^$' "$pred" | sed 's/^/  /' | head -n 30
  { echo "pre=$saved"; grep -m1 '^predicted.blob=' "$pred"; } > "$out/.pending-install"
}

post() {
  local out pending pre_file want now tries=0 saved
  out="$(phone_config_dir 2>&1)" || { say "NOT CHECKED: $out"; return; }
  pending="$out/.pending-install"
  if other_package; then
    say "post-install: debug/debugFast package installed; com.appblock's rules were not in play"
  fi
  now="$tmpd/now.txt"
  # The updated app migrates its stored rules on its first load after the update, which needs the
  # accessibility service to reconnect. Poll briefly rather than read a pre-migration blob.
  while :; do
    snap "$now" || return
    want="$(sed -n 's/^predicted.blob=//p' "$pending" 2>/dev/null | head -n 1)"
    [ -z "$want" ] || [ "$(blob_of "$now")" = "$want" ] && break
    tries=$((tries + 5)); [ $tries -ge "$POST_WAIT" ] && break
    sleep 5
  done
  saved="$(save_snapshot "$now" 2>&1)" || { say "NOT CHECKED: $saved"; return; }
  say "phone after install: $(grep -m1 '^app.versionName=' "$now" | sed 's/.*=//') ($(grep -m1 '^app.versionCode=' "$now" | sed 's/.*=//')), stored rules v$(stored_version_of "$now"); logged $(basename "$saved")"
  pre_file="$(sed -n 's/^pre=//p' "$pending" 2>/dev/null | head -n 1)"
  if [ -z "$want" ]; then
    say "matches prediction: UNKNOWN (no pre-install prediction recorded)"
  elif [ "$(blob_of "$now")" = "$want" ]; then
    say "matches prediction: YES (stored rules are exactly the predicted ones)"
  else
    say "matches prediction: NO (or the app has not reloaded its rules yet; re-run tools/phone-config/snapshot.sh in a minute)"
  fi
  if [ -n "$pre_file" ] && [ -f "$pre_file" ]; then
    local d
    d="$(diff "$pre_file" "$now" | grep -E '^[<>] (target|exceptionWindow|domain|stored)' | sed 's/^< /  before: /; s/^> /  after:  /')"
    if [ -z "$d" ]; then say "actual rule changes vs pre-install reading: none"
    else say "actual rule changes vs pre-install reading:"; printf '%s\n' "$d" | head -n 16; fi
  fi
  rm -f "$pending"
}

case "$phase" in
  pre) pre ;;
  post) post ;;
  *) say "NOT CHECKED: install-check.sh needs pre|post" ;;
esac
exit 0
