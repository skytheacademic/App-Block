#!/usr/bin/env bash
# The phone-config check behind the install hooks (.claude/hooks/guard-apk-install.sh and
# post-install-check.sh).
#
#   install-check.sh pre  "<install command>" [cwd]   # before: fresh snapshot, drift, prediction
#   install-check.sh post "<install command>" [cwd]   # after: re-snapshot, compare with the prediction
#
# pre prints, in this order: the VERDICT line, per-target counts, why anything is NOT CHECKED, the
# full report's path, at most $APPBLOCK_SUMMARY_LINES detail lines (then "TRUNCATED, N more lines"),
# and LAST a machine-readable line:
#   RESULT=NO_CHANGE    only when EVERY step succeeded: phone read, an earlier reading exists and
#                       nothing drifted, every install target identified, any APK's versionCode
#                       equals the source's, and the prediction printed rules.identical=yes,
#                       seed.mayAdd=0 and verdict=NO CHANGE (or every target is another package)
#   RESULT=CHANGE       drift or a predicted change
#   RESULT=NOT_CHECKED  anything could not be established
# The guard stays silent only on RESULT=NO_CHANGE; everything else asks the owner.
#
# Read-only on the phone (snapshot.sh). Writes only to <Dropbox>/phone-config/ (snapshots, the full
# report install-check-*.txt, and .pending-install between pre and post). Never inside a git work tree.
#
# Test seams (set by tools/phone-config/tests/, never needed by hand):
#   APPBLOCK_PREDICT_CMD  run instead of gradle; gets the snapshot path as $1, prints the prediction
#   APPBLOCK_AAPT         the aapt binary (default: newest Android SDK build-tools aapt/aapt2)

set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
. "$HERE/lib.sh"
phase="${1:-}"
cmd="${2:-}"
cwd="${3:-$PWD}"
GRADLE_TIMEOUT="${APPBLOCK_PREDICT_TIMEOUT:-200}"
POST_BUDGET="${APPBLOCK_POST_BUDGET:-70}"       # whole post phase, seconds (the hook allows 90)
SUMMARY_LINES="${APPBLOCK_SUMMARY_LINES:-40}"
START=$SECONDS

tmpd="$(mktemp -d)"
trap 'rm -rf "$tmpd"' EXIT

say() { printf '%s\n' "$*"; }
not_checked=()
nc() { not_checked+=("$*"); }

# ---------------------------------------------------------------- install targets
# One line per target: "<kind>|<detail>", kind = release-source | release-apk | other | unknown.
# Other packages (com.appblock.debug / .fast, or any non-com.appblock APK) never touch com.appblock's
# stored rules. Classification is by exact gradle task name or by the APK's own manifest (aapt), never
# by a substring of the command: "installRelease installDebug" is a release install, and a release
# APK in a folder called debugFast-try is a release APK.
find_aapt() {
  if [ -n "${APPBLOCK_AAPT:-}" ]; then echo "$APPBLOCK_AAPT"; return; fi
  local sdk c best=""
  for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "${LOCALAPPDATA:-}/Android/Sdk" "$HOME/AppData/Local/Android/Sdk" "$HOME/Android/Sdk"; do
    [ -n "$sdk" ] && [ -d "$sdk/build-tools" ] || continue
    for c in $(ls -1 "$sdk/build-tools" 2>/dev/null | sort -V); do
      for b in aapt aapt.exe aapt2 aapt2.exe; do [ -x "$sdk/build-tools/$c/$b" ] && best="$sdk/build-tools/$c/$b"; done
    done
    [ -n "$best" ] && { echo "$best"; return; }
  done
}
source_version_code() {
  local v
  v="$(grep -E '^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*[0-9]+[[:space:]]*$' "$REPO/app/build.gradle.kts" 2>/dev/null)"
  [ "$(printf '%s\n' "$v" | grep -c .)" -eq 1 ] || return 1
  printf '%s' "$v" | tr -dc '0-9'
}
apk_paths() {   # every *.apk the command names, quotes honoured, \ -> /
  printf '%s' "$cmd" | tr '\\' '/' | tr '\n\t' '  ' \
    | grep -Eio '"[^"]*\.apk"|'"'"'[^'"'"']*\.apk'"'"'|[^ "'"'"';&|=(),@]+\.apk' | tr -d '"'"'"
}
targets() {
  local n tok task apk p badge pkg vc src
  n="$(printf '%s' "$cmd" | norm_cmd)"
  while IFS= read -r tok; do
    [ -n "$tok" ] || continue
    task="${tok##*:}"
    case "$task" in
      installRelease) echo "release-source|gradle $tok (built from this checkout)" ;;
      installDebug) echo "other|gradle $tok (com.appblock.debug)" ;;
      installDebugFast) echo "other|gradle $tok (com.appblock.fast)" ;;
      *) echo "unknown|gradle task '$tok' is not one of installRelease/installDebug/installDebugFast (abbreviated or unknown; cannot tell which variant)" ;;
    esac
  done <<EOF
$(printf '%s' "$cmd" | gradle_install_tokens)
EOF
  if printf '%s' "$n" | grep -Eq "$HOOKLIB_PM_RE"; then
    echo "unknown|pm / cmd package install runs on the phone; its APK cannot be read from here"
  fi
  if printf '%s' "$n" | grep -Eq "$HOOKLIB_ADB_RE"; then
    local any=0
    while IFS= read -r apk; do
      [ -n "$apk" ] || continue
      any=1
      case "$apk" in /*|[A-Za-z]:/*) p="$apk" ;; *) p="$(printf '%s' "$cwd" | tr '\\' '/')/$apk" ;; esac
      if [ ! -f "$p" ]; then echo "unknown|APK not found: $apk"; continue; fi
      local aapt; aapt="$(find_aapt)"
      if [ -z "$aapt" ]; then echo "unknown|no aapt (Android SDK build-tools) to read $apk"; continue; fi
      badge="$(timeout 30 "$aapt" dump badging "$p" 2>/dev/null | tr -d '\r' | grep -m1 '^package:')"
      pkg="$(printf '%s' "$badge" | sed -n "s/.* name='\([^']*\)'.*/\1/p")"
      vc="$(printf '%s' "$badge" | sed -n "s/.* versionCode='\([0-9]*\)'.*/\1/p")"
      if [ -z "$pkg" ] || [ -z "$vc" ]; then echo "unknown|cannot read package/versionCode of $apk"; continue; fi
      if [ "$pkg" != "com.appblock" ]; then echo "other|$apk ($pkg $vc)"; continue; fi
      src="$(source_version_code)" || { echo "unknown|cannot read versionCode from app/build.gradle.kts"; continue; }
      if [ "$vc" != "$src" ]; then
        echo "unknown|$apk is com.appblock versionCode $vc but this checkout's source is $src - the prediction would be for the wrong build"
      else
        echo "release-apk|$apk (com.appblock $vc = source)"
      fi
    done <<EOF
$(apk_paths)
EOF
    [ "$any" -eq 1 ] || echo "unknown|adb install with no .apk path visible in the command"
  fi
}

# ---------------------------------------------------------------- phone
snap() {   # snap <file>: fresh snapshot; on failure records why and returns 1
  local err="$tmpd/snap.err" rc
  bash "$HERE/snapshot.sh" --print > "$1" 2> "$err"
  rc=$?
  if [ $rc -ne 0 ]; then
    case $rc in
      2) nc "phone unreachable ($(head -c 160 "$err" | tr '\n' ' '))" ;;
      3) nc "config dump missing ($(head -c 160 "$err" | tr '\n' ' '))" ;;
      *) nc "snapshot failed, exit $rc ($(head -c 160 "$err" | tr '\n' ' '))" ;;
    esac
    return 1
  fi
  blob_of "$1" >/dev/null || { nc "snapshot has no single final blob= line"; return 1; }
}
val() { grep -m1 "^$1=" "$2" 2>/dev/null | sed 's/^[^=]*=//'; }

# ---------------------------------------------------------------- pre
pre() {
  local out prev="$tmpd/prev.txt" fresh="$tmpd/fresh.txt" saved="" full="$tmpd/full.txt" pred="$tmpd/pred.txt"
  local drift_n="?" predicted="n/a" any_release=0 phone_ok=0 pred_ok=0 changes=0 tlist kinds
  : > "$full"
  out="$(phone_config_dir 2>&1)" || { nc "$out"; out=""; }

  tlist="$(targets)"
  kinds="$(printf '%s\n' "$tlist" | cut -d'|' -f1 | sort -u | tr '\n' ' ')"
  if [ -z "$tlist" ]; then nc "no install target recognised in the command"; fi
  printf '%s\n' "$tlist" | grep '^unknown|' | cut -d'|' -f2- | while IFS= read -r r; do [ -n "$r" ] && echo "$r"; done > "$tmpd/unk"
  while IFS= read -r r; do nc "$r"; done < "$tmpd/unk"
  case " $kinds" in *" release-source "*|*" release-apk "*) any_release=1 ;; esac

  if [ -n "$out" ]; then
    [ -f "$out/latest.txt" ] && cp "$out/latest.txt" "$prev"
    rm -f "$out/.pending-install"
    if snap "$fresh"; then
      phone_ok=1
      saved="$(save_snapshot "$fresh" 2>&1)" || { nc "$saved"; saved=""; }
      {
        say "phone now: $(val app.versionName "$fresh") ($(val app.versionCode "$fresh")), stored rules v$(val stored.version "$fresh")${saved:+; logged $(basename "$saved")}"
        if [ -f "$prev" ]; then
          diff "$prev" "$fresh" | grep -E '^[<>] ' | grep -v '^[<>] blob=' | sed 's/^< /  was: /; s/^> /  now: /' > "$tmpd/drift"
          drift_n="$(grep -c . "$tmpd/drift")"
          say "drift since last reading: $drift_n line(s)"
          cat "$tmpd/drift"
        else
          say "drift since last reading: UNKNOWN (no earlier reading in phone-config/)"
        fi
      } >> "$full"
      [ -f "$prev" ] || nc "no earlier reading to compare with (drift unknown)"
    fi
  fi

  say "install targets:" >> "$full"
  printf '%s\n' "$tlist" | sed 's/^/  /' >> "$full"

  if [ $any_release -eq 1 ] && [ $phone_ok -eq 1 ]; then
    local rc
    if [ -n "${APPBLOCK_PREDICT_CMD:-}" ]; then
      timeout "$GRADLE_TIMEOUT" bash -c "$APPBLOCK_PREDICT_CMD \"\$1\"" _ "$fresh" > "$pred" 2> "$tmpd/gradle.err"; rc=$?
    else
      ( cd "$REPO" && timeout "$GRADLE_TIMEOUT" ./gradlew -q :app:predictInstall -Psnapshot="$fresh" -PpredictOut="$tmpd/report.txt" ) > "$pred" 2> "$tmpd/gradle.err"; rc=$?
    fi
    tr -d '\r' < "$pred" > "$pred.n" && mv "$pred.n" "$pred"
    if [ $rc -eq 124 ]; then nc "prediction timed out after ${GRADLE_TIMEOUT}s"
    elif [ $rc -ne 0 ] || [ "$(grep -c '^verdict=' "$pred")" -ne 1 ]; then
      nc "prediction failed (exit $rc: $(grep -m1 -E 'wrong|rror' "$tmpd/gradle.err" | head -c 160))"
    else
      pred_ok=1
      { say "prediction (release, com.appblock):"; grep -v -e '^predicted.blob=' -e '^$' "$pred" | sed 's/^/  /'; } >> "$full"
      predicted="$(grep -m1 '^changes: ' "$pred" | sed 's/^changes: //')"
      [ "$(val verdict "$pred")" = "NO CHANGE" ] && [ "$(val rules.identical "$pred")" = "yes" ] \
        && [ "$(val seed.mayAdd "$pred")" = "0" ] || changes=1
      grep -q '^verdict=NOT CHECKED' "$pred" && nc "prediction could not read the snapshot"
      [ -n "$out" ] && { echo "pre=$saved"; grep -m1 '^predicted.blob=' "$pred"; echo "seed.mayAdd=$(val seed.mayAdd "$pred")"; } > "$out/.pending-install"
    fi
  elif [ $any_release -eq 0 ] && [ -n "$tlist" ]; then
    say "prediction: every target is another package (com.appblock.debug / .fast / not App-Block); com.appblock's rules are not touched" >> "$full"
  fi

  # Drift counts as a change; unknown drift is already NOT CHECKED.
  [ "$drift_n" != "?" ] && [ "$drift_n" -gt 0 ] && changes=1

  # Full report, to the Dropbox only.
  local report=""
  if [ -n "$out" ]; then
    report="$(new_file "$out" install-check- txt 2>&1)" && cp "$full" "$report" || { nc "cannot write the full report ($report)"; report=""; }
  fi

  local result verdict
  if [ ${#not_checked[@]} -gt 0 ]; then result=NOT_CHECKED; verdict="NOT CHECKED"
  elif [ $changes -eq 1 ]; then result=CHANGE; verdict="CHANGE"
  else result=NO_CHANGE; verdict="NO CHANGE"; fi
  [ $changes -eq 1 ] && [ "$result" = NOT_CHECKED ] && verdict="NOT CHECKED + CHANGE"

  say "VERDICT: $verdict (drift: $( [ "$drift_n" = "?" ] && echo unknown || echo "$drift_n line(s)"); predicted: $predicted; targets: ${kinds% })"
  # Per-target counts: prediction lines "  [LOOSEN] Label: ..." and drift lines "  was/now: target <key> ...".
  {
    [ $pred_ok -eq 1 ] && grep -E '^  \[(LOOSEN|TIGHTEN|NEUTRAL)\] ' "$pred" | sed -E 's/^  \[([A-Z]+)\] ([^:]*):?.*/\2|\1/'
    [ -f "$tmpd/drift" ] && sed -n -E 's/^  (was|now): target ([^ ]+) .*/\2|DRIFT/p' "$tmpd/drift"
  } | awk -F'|' 'NF == 2 { k = $1; c[k, $2]++; if (!(k in seen)) { seen[k] = 1; order[++n] = k } }
      END { if (n == 0) { print "per target: none"; exit }
            for (i = 1; i <= n; i++) { k = order[i]; s = ""
              split("LOOSEN TIGHTEN NEUTRAL DRIFT", ks, " ")
              for (j = 1; j <= 4; j++) if ((k, ks[j]) in c) s = s (s ? ", " : "") c[k, ks[j]] " " tolower(ks[j])
              print "per target: " k ": " s } }'
  for r in "${not_checked[@]+"${not_checked[@]}"}"; do say "NOT CHECKED: $r"; done
  [ -n "$report" ] && say "full report: $report"
  local total; total="$(grep -c '' "$full")"
  head -n "$SUMMARY_LINES" "$full"
  if [ "$total" -gt "$SUMMARY_LINES" ]; then
    say "TRUNCATED, $((total - SUMMARY_LINES)) more lines - full report: ${report:-(not saved)}"
    [ "$result" = NO_CHANGE ] && result=NOT_CHECKED
  fi
  say "RESULT=$result"
}

# ---------------------------------------------------------------- post
post() {
  local out pending now="$tmpd/now.txt" want pre_file saved mayadd
  out="$(phone_config_dir 2>&1)" || { say "NOT CHECKED: $out"; return; }
  pending="$out/.pending-install"
  want="$(sed -n 's/^predicted.blob=//p' "$pending" 2>/dev/null | head -n 1)"
  mayadd="$(sed -n 's/^seed.mayAdd=//p' "$pending" 2>/dev/null | head -n 1)"
  pre_file="$(sed -n 's/^pre=//p' "$pending" 2>/dev/null | head -n 1)"
  # Each adb call is capped short so the whole phase fits $POST_BUDGET (3 calls per snapshot).
  export APPBLOCK_ADB_TIMEOUT="${APPBLOCK_ADB_TIMEOUT:-8}"
  # The updated app migrates its rules on its first load after the update (the accessibility service
  # has to reconnect). Poll until the blob matches, or the budget runs out.
  while :; do
    not_checked=()
    snap "$now" || { say "NOT CHECKED: ${not_checked[0]}"; return; }
    [ -z "$want" ] || [ "$(blob_of "$now")" = "$want" ] && break
    [ $((SECONDS - START + 5 + 3 * APPBLOCK_ADB_TIMEOUT)) -ge "$POST_BUDGET" ] && break
    sleep 5
  done
  saved="$(save_snapshot "$now" 2>&1)" || { say "NOT CHECKED: $saved"; return; }
  say "phone after install: $(val app.versionName "$now") ($(val app.versionCode "$now")), stored rules v$(val stored.version "$now"); logged $(basename "$saved")"
  if [ -z "$want" ]; then
    say "matches prediction: UNKNOWN (no pre-install prediction recorded)"
  elif [ "$(blob_of "$now")" = "$want" ]; then
    say "matches prediction: YES (stored rules are exactly the predicted ones)"
  elif [ -n "$mayadd" ] && [ "$mayadd" != "0" ]; then
    say "matches prediction: NO, EXPECTED-ISH - the prediction does not model seed.txt, which may add $mayadd app(s)/site(s); check the actual changes below"
  else
    say "matches prediction: NO (or the app has not reloaded its rules yet; re-run tools/phone-config/snapshot.sh in a minute)"
  fi
  if [ -n "$pre_file" ] && [ -f "$pre_file" ]; then
    local d
    d="$(diff "$pre_file" "$now" | grep -E '^[<>] (target|exceptionWindow|domain|stored)' | sed 's/^< /  before: /; s/^> /  after:  /')"
    if [ -z "$d" ]; then say "actual rule changes vs pre-install reading: none"
    else
      say "actual rule changes vs pre-install reading: $(printf '%s\n' "$d" | grep -c .) line(s)"
      printf '%s\n' "$d" | head -n 16
      [ "$(printf '%s\n' "$d" | grep -c .)" -gt 16 ] && say "TRUNCATED - compare $pre_file with $saved"
    fi
  fi
  rm -f "$pending"
}

case "$phase" in
  pre) pre ;;
  post) post ;;
  *) say "NOT CHECKED: install-check.sh needs pre|post"; say "RESULT=NOT_CHECKED" ;;
esac
exit 0
