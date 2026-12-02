#!/usr/bin/env bash
# PreToolUse guard (Bash|PowerShell): any command that installs an APK on the phone
# forces a permission prompt the owner must answer, whatever the permission mode.
# Owner's rule 2026-12-01: never assume the phone's current block settings; read them,
# say whether the install changes any of them, and wait for the owner's yes.
#
# v2 (0.15.0): before asking, it READS the phone and puts the result in the prompt:
#   1. a fresh read-only snapshot of the phone's rules (tools/phone-config/snapshot.sh),
#      logged to <Dropbox>/phone-config/
#   2. drift: that snapshot vs the last saved one (phone-config/latest.txt)
#   3. the prediction for this install (./gradlew :app:predictInstall)
# Anything that fails reads "NOT CHECKED" — the decision is still "ask", never "allow".
#
# The same file lives in the Dropbox project's .claude/hooks/ and the code repo's .claude/hooks/.
# Plain bash + grep + sed only (no jq/python) so it works on every machine with Git Bash.

payload="$(cat)"

# The command alone (not the whole payload), JSON-unescaped enough to read.
cmd="$(printf '%s' "$payload" | tr -d '\n' | sed -n 's/.*"command"[[:space:]]*:[[:space:]]*"\(\([^"\\]\|\\.\)*\)".*/\1/p' | sed 's/\\"/"/g; s/\\\\/\\/g')"
[ -n "$cmd" ] || cmd="$payload"

INSTALL_RE='adb(\.exe)?[^|;&]*[[:space:]](install|install-multiple|install-multi-package)([[:space:]]|$|\\|")|[[:space:]]pm[[:space:]]+install|cmd[[:space:]]+package[[:space:]]+install|gradlew(\.bat)?[^|;&]*[[:space:]:]install[A-Z]'
printf '%s' "$cmd" | grep -Eiq "$INSTALL_RE" || exit 0

json_escape() { sed 's/\\/\\\\/g; s/"/\\"/g; s/\t/ /g' | tr -d '\r' | awk 'BEGIN{ORS="\\n"} {print}'; }

# The code repo whose tools/ do the check: the APK's own checkout if the command names one, then
# $APPBLOCK_REPO, the session's project, the payload's cwd, and the two known clones.
find_repo() {
  local c apk cwd
  apk="$(printf '%s' "$cmd" | grep -Eo '[^ "'"'"']+\.apk' | head -n 1)"
  case "$apk" in */app/build/*) c="${apk%%/app/build/*}"; [ -f "$c/tools/phone-config/install-check.sh" ] && { echo "$c"; return; } ;; esac
  cwd="$(printf '%s' "$payload" | tr -d '\n' | sed -n 's/.*"cwd"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | sed 's/\\\\/\//g')"
  for c in "${APPBLOCK_REPO:-}" "${CLAUDE_PROJECT_DIR:-}" "$cwd" \
           "C:/Users/adamk/Documents/GitHub/App-Block" "/c/Users/adamk/Documents/GitHub/App-Block" "Z:/GitHub/App-Block" "/z/GitHub/App-Block"; do
    [ -n "$c" ] && [ -f "$c/tools/phone-config/install-check.sh" ] && { echo "$c"; return; }
  done
}

repo="$(find_repo)"
if [ -n "$repo" ]; then
  check="$(bash "$repo/tools/phone-config/install-check.sh" pre "$cmd" 2>&1 | head -c 3000)"
  [ -n "$check" ] || check="NOT CHECKED: the check printed nothing"
else
  check="NOT CHECKED: no App-Block checkout with tools/phone-config/install-check.sh found (set APPBLOCK_REPO)"
fi

reason="APK install to the phone (App-Block rule, CLAUDE.md).
--- PHONE CONFIG CHECK (automatic, read-only) ---
$check
--- RULE ---
Before approving: the agent must have (1) shown the phone's CURRENT rules from the check above (or the Apps/Today tab), not source defaults; (2) said in chat whether this build changes ANY existing block setting (hours, caps, rows) and exactly what, before -> after; (3) got the owner's yes in chat. If the check says NOT CHECKED, or any of that is missing, deny."

printf '{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"ask","permissionDecisionReason":"%s"}}\n' "$(printf '%s' "$reason" | json_escape)"
exit 0
