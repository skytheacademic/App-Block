#!/usr/bin/env bash
# PreToolUse (Bash|PowerShell): DENIES `git add` / `git commit` / `git push` when a phone config
# snapshot could reach GitHub — by its marker in the content involved, or by a phone-config/ path.
# A Claude hook, so `--no-verify` (which skips .githooks/) does not get past it.
#
# Checks, by subcommand (in the repo the command runs in: `git -C <dir>`, `cd <dir> &&`, or cwd):
#   add    → the command's own text, plus everything `git add -A` could pick up (leak-scan worktree)
#   commit → the index (leak-scan staged), plus the work tree for `commit -a`/`--all`
#   push   → every local commit no remote has yet, full patches (leak-scan unpushed)
# The scanner is tools/phone-config/leak-scan.sh in that repo; if it is missing, a built-in fallback
# scans the index and the command text.
#
# The same file lives in the Dropbox project's .claude/hooks/ and the code repo's .claude/hooks/.
# Plain bash + git + grep + sed (no jq/python).

payload="$(cat)"
cmd="$(printf '%s' "$payload" | tr -d '\n' | sed -n 's/.*"command"[[:space:]]*:[[:space:]]*"\(\([^"\\]\|\\.\)*\)".*/\1/p' | sed 's/\\"/"/g; s/\\\\/\\/g')"
[ -n "$cmd" ] || exit 0

# Only git add / commit / push (options may come first: `git -C x commit`). Over-matching only costs a scan.
GIT_RE='(^|[^[:alnum:]_.-])git(\.exe)?[[:space:]][^|;&]*(add|commit|push)([[:space:]]|$)'
printf '%s' "$cmd" | grep -Eq "$GIT_RE" || exit 0

MARKER="APPBLOCK-PHONE-""CONFIG-SNAPSHOT"
reasons=""
add_reason() { reasons="${reasons}${reasons:+; }$1"; }

# The command text itself: the marker, or a phone-config/ path that is not this tooling's own dir.
if printf '%s' "$cmd" | grep -qF "$MARKER"; then add_reason "the command text contains the phone-config snapshot marker"; fi
if printf '%s' "$cmd" | grep -Eo '[^ "'"'"']*phone-config[^ "'"'"']*|[^ "'"'"']*\.snapshot\.txt' \
     | grep -Ev '(^|/)tools/phone-config(/|$)' | grep -Eq 'phone-config/|phone-config$|\.snapshot\.txt'; then
  add_reason "the command names a phone-config/ or *.snapshot.txt path"
fi

# Where git will run.
dir="$(printf '%s' "$cmd" | sed -n 's/.*git\(\.exe\)\{0,1\}[[:space:]]\{1,\}-C[[:space:]]\{1,\}"\{0,1\}\([^" ]*\)"\{0,1\}.*/\2/p' | head -n 1)"
[ -n "$dir" ] || dir="$(printf '%s' "$cmd" | sed -n 's/^[[:space:]]*\(cd\|Set-Location\|pushd\)[[:space:]]\{1,\}"\{0,1\}\([^";&|]*[^";&| ]\)"\{0,1\}[[:space:]]*\(&&\|;\).*/\2/p' | head -n 1)"
[ -n "$dir" ] || dir="$(printf '%s' "$payload" | tr -d '\n' | sed -n 's/.*"cwd"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | sed 's/\\\\/\//g')"
[ -n "$dir" ] && cd "$dir" 2>/dev/null
top="$(git rev-parse --show-toplevel 2>/dev/null)"

scan() {  # scan <mode>
  local out
  if [ -n "$top" ] && [ -f "$top/tools/phone-config/leak-scan.sh" ]; then
    out="$(bash "$top/tools/phone-config/leak-scan.sh" "$1" 2>&1)" || add_reason "$(printf '%s' "$out" | grep -v REFUSED | tr '\n' ' ' | head -c 400)"
  elif [ -n "$top" ]; then
    # Fallback for a checkout without the scanner: index content and paths.
    git grep --cached -I -q -F "$MARKER" 2>/dev/null && add_reason "staged content contains the snapshot marker"
    git diff --cached --name-only | grep -Ev '^tools/phone-config/' | grep -Eq '(^|/)phone-config/|\.snapshot\.txt$' \
      && add_reason "staged phone-config/ path"
  fi
}

if [ -n "$top" ]; then
  if printf '%s' "$cmd" | grep -Eq '[[:space:]]add([[:space:]]|$)'; then scan worktree; scan staged; fi
  if printf '%s' "$cmd" | grep -Eq '[[:space:]]commit([[:space:]]|$)'; then
    scan staged
    printf '%s' "$cmd" | grep -Eq '[[:space:]](-a|--all|-[[:alnum:]]*a[[:alnum:]]*)([[:space:]]|$)' && scan worktree
  fi
  if printf '%s' "$cmd" | grep -Eq '[[:space:]]push([[:space:]]|$)'; then scan unpushed; scan staged; fi
fi

[ -z "$reasons" ] && exit 0

json_escape() { sed 's/\\/\\\\/g; s/"/\\"/g; s/\t/ /g' | tr -d '\r' | awk 'BEGIN{ORS="\\n"} {print}'; }
reason="BLOCKED: a phone config snapshot must never reach GitHub (the App-Block repo is public; owner's rule). Found: $reasons. Snapshots belong in the Dropbox project folder's phone-config/ only. Unstage/remove the file (git restore --staged <file>; git rm --cached <file>) or rewrite the commit before pushing. This hook cannot be bypassed with --no-verify."
printf '{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"deny","permissionDecisionReason":"%s"}}\n' "$(printf '%s' "$reason" | json_escape)"
exit 0
