#!/usr/bin/env bash
# PreToolUse guard (Bash|PowerShell): before any command that installs an APK on the phone, READ the
# phone and decide whether the owner has to be asked. Owner's rules: never assume the phone's block
# settings (2026-12-01); prompt only when something changes (2026-12-02).
#
# It runs tools/phone-config/install-check.sh pre: a fresh read-only snapshot of the phone's rules
# (logged to <Dropbox>/phone-config/), drift vs the last saved reading, and the prediction for this
# install. Then:
#   last line exactly RESULT=NO_CHANGE, nothing else wrong  -> prints NOTHING (no decision; the normal
#                                                             permission rules apply — never "allow")
#   anything else (drift, predicted change, NOT CHECKED, truncated, failed, timed out, no checkout,
#   output too long)                                        -> "ask", with the check's summary
# "No change" is a positive result the check prints only when every step succeeded; it is never
# inferred from missing text.
#
# The same file lives in the Dropbox project's .claude/hooks/ and the code repo's .claude/hooks/.
# Plain bash + grep + sed + awk (no jq/python) so it works on every machine with Git Bash.

HL="$(dirname "$0")/hooklib.sh"
# shellcheck source=hooklib.sh
. "$HL" || { printf '{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"ask","permissionDecisionReason":"App-Block install guard: hooklib.sh missing"}}\n'; exit 0; }

payload="$(cat)"
cmd="$(printf '%s' "$payload" | json_get command)"
[ -n "$cmd" ] || cmd="$payload"
is_install "$cmd" || exit 0

CHECK_TIMEOUT="${APPBLOCK_CHECK_TIMEOUT:-270}"   # under the hook's 300 s, so this script always answers
MAX_CHARS=6000

ask() {
  local reason
  reason="APK install to the phone (App-Block rule, CLAUDE.md).
--- PHONE CONFIG CHECK (automatic, read-only) ---
$1
--- RULE ---
This prompt appears because the check could not show 'no change' (see VERDICT above). Before approving: the agent must have (1) shown the phone's CURRENT rules from the check above (or the Apps/Today tab), not source defaults; (2) said in chat whether this build changes ANY existing block setting (hours, caps, rows) and exactly what, before -> after; (3) got the owner's yes in chat. If the check says NOT CHECKED or TRUNCATED and the agent has not read the full report, deny."
  printf '{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"ask","permissionDecisionReason":"%s"}}\n' \
    "$(printf '%s' "$reason" | json_escape)"
  exit 0
}

# The code repo whose tools/ do the check: the APK's own checkout if the command names one, then
# $APPBLOCK_REPO, the session's project, the payload's cwd, and the known clones.
find_repo() {
  local c apk cwd
  apk="$(printf '%s' "$cmd" | tr '\\' '/' | grep -Eio '[^ "'"'"'=]+\.apk' | head -n 1)"
  case "$apk" in */app/build/*) c="${apk%%/app/build/*}"; [ -f "$c/tools/phone-config/install-check.sh" ] && { echo "$c"; return; } ;; esac
  cwd="$(printf '%s' "$payload" | json_get cwd | tr '\\' '/')"
  { [ -n "${APPBLOCK_KNOWN_REPOS:-}" ] || printf '%s\n' "$cwd"; known_repos; } | while IFS= read -r c; do
    [ -n "$c" ] && [ -f "$c/tools/phone-config/install-check.sh" ] && { echo "$c"; break; }
  done
}

repo="$(find_repo)"
[ -n "$repo" ] || ask "VERDICT: NOT CHECKED - no App-Block checkout with tools/phone-config/install-check.sh found (set APPBLOCK_REPO)"

out="$(timeout "$CHECK_TIMEOUT" bash "$repo/tools/phone-config/install-check.sh" pre "$cmd" "$(printf '%s' "$payload" | json_get cwd)" 2>&1)"
rc=$?
[ $rc -eq 124 ] && ask "VERDICT: NOT CHECKED - the check timed out after ${CHECK_TIMEOUT}s
$(printf '%s' "$out" | head -c 3000)"
[ $rc -eq 0 ] || ask "VERDICT: NOT CHECKED - the check exited $rc
$(printf '%s' "$out" | head -c 3000)"
[ -n "$out" ] || ask "VERDICT: NOT CHECKED - the check printed nothing"
if [ "${#out}" -gt "$MAX_CHARS" ]; then
  ask "$(printf '%s' "$out" | head -c "$MAX_CHARS")
TRUNCATED by the guard after $MAX_CHARS characters (the full report path is near the top of the check's output)"
fi

last="$(printf '%s\n' "$out" | sed '/^[[:space:]]*$/d' | tail -n 1 | tr -d '\r')"
results="$(printf '%s\n' "$out" | grep -c '^RESULT=')"
if [ "$last" = "RESULT=NO_CHANGE" ] && [ "$results" -eq 1 ] \
   && ! printf '%s\n' "$out" | grep -Eq 'NOT CHECKED|TRUNCATED'; then
  exit 0   # no decision: the install goes through the normal permission rules, unprompted by this hook
fi
ask "$out"
