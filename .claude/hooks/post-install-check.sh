#!/usr/bin/env bash
# PostToolUse (Bash|PowerShell): after an APK install, re-read the phone's rules and report whether
# they now match what guard-apk-install.sh predicted (tools/phone-config/install-check.sh post).
# Read-only on the phone. Reports to the agent (additionalContext) and the owner (systemMessage).
# Bounded: the whole check is killed after $APPBLOCK_POST_TIMEOUT (80 s; the hook's limit is 90 s).
# Heredoc bodies written with cat/tee are ignored, so writing a script that mentions an install does
# not trigger a phone read.
# The same file lives in the Dropbox project's .claude/hooks/ and the code repo's .claude/hooks/.

. "$(dirname "$0")/hooklib.sh" || exit 0

payload="$(cat)"
cmd="$(printf '%s' "$payload" | json_get command)"
[ -n "$cmd" ] || exit 0
is_install "$(printf '%s\n' "$cmd" | strip_file_heredocs)" || exit 0

POST_TIMEOUT="${APPBLOCK_POST_TIMEOUT:-80}"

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
if [ -n "$repo" ]; then
  check="$(timeout "$POST_TIMEOUT" bash "$repo/tools/phone-config/install-check.sh" post "$cmd" 2>&1)"
  [ $? -eq 124 ] && check="$check
NOT CHECKED: the post-install check timed out after ${POST_TIMEOUT}s"
  if [ "${#check}" -gt 4000 ]; then check="$(printf '%s' "$check" | head -c 4000)
TRUNCATED after 4000 characters"; fi
else
  check="NOT CHECKED: no App-Block checkout with tools/phone-config/install-check.sh found (set APPBLOCK_REPO)"
fi
msg="$(printf 'POST-INSTALL PHONE CONFIG CHECK (read-only)\n%s' "$check" | json_escape)"
printf '{"systemMessage":"%s","hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"%s"}}\n' "$msg" "$msg"
exit 0
