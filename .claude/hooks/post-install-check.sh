#!/usr/bin/env bash
# PostToolUse (Bash|PowerShell): after an APK install, re-read the phone's rules and report whether
# they now match what guard-apk-install.sh predicted (tools/phone-config/install-check.sh post).
# Read-only on the phone. Reports to the agent (additionalContext) and the owner (systemMessage).
# The same file lives in the Dropbox project's .claude/hooks/ and the code repo's .claude/hooks/.

payload="$(cat)"
cmd="$(printf '%s' "$payload" | tr -d '\n' | sed -n 's/.*"command"[[:space:]]*:[[:space:]]*"\(\([^"\\]\|\\.\)*\)".*/\1/p' | sed 's/\\"/"/g; s/\\\\/\\/g')"
[ -n "$cmd" ] || exit 0

INSTALL_RE='adb(\.exe)?[^|;&]*[[:space:]](install|install-multiple|install-multi-package)([[:space:]]|$|\\|")|[[:space:]]pm[[:space:]]+install|cmd[[:space:]]+package[[:space:]]+install|gradlew(\.bat)?[^|;&]*[[:space:]:]install[A-Z]'
printf '%s' "$cmd" | grep -Eiq "$INSTALL_RE" || exit 0

json_escape() { sed 's/\\/\\\\/g; s/"/\\"/g; s/\t/ /g' | tr -d '\r' | awk 'BEGIN{ORS="\\n"} {print}'; }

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
  check="$(bash "$repo/tools/phone-config/install-check.sh" post "$cmd" 2>&1 | head -c 3000)"
else
  check="NOT CHECKED: no App-Block checkout with tools/phone-config/install-check.sh found (set APPBLOCK_REPO)"
fi
msg="$(printf 'POST-INSTALL PHONE CONFIG CHECK (read-only)\n%s' "$check" | json_escape)"
printf '{"systemMessage":"%s","hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"%s"}}\n' "$msg" "$msg"
exit 0
