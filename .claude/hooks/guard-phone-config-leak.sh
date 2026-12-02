#!/usr/bin/env bash
# PreToolUse (Bash|PowerShell): keeps phone config snapshots off GitHub (the App-Block repo is
# public; owner's rule). DENY BY DEFAULT: it does not try to parse every way a command could push.
#
# Any command that mentions git, gh, curl, wget, ssh/scp/rsync, Invoke-WebRequest/RestMethod or a URL
# (after unescaping: line continuations, quotes, "git", & 'git', backticks):
#   1. bypasses are denied outright: --no-verify, `git commit -n`, any core.hooksPath override
#      (except setting it to .githooks), GIT_CONFIG_* / --config-env, git send-pack;
#   2. the command text itself is scanned;
#   3. every existing file the command names is scanned (gh --body-file, gh gist create, curl -d @f);
#   4. EVERY App-Block repo the session can reach (the cwd's, any -C / cd / --git-dir / GIT_DIR
#      target, the session project, the known clones — and through them all their worktrees, which
#      share refs) is scanned with `leak-scan.sh unpushed` (all local refs origin lacks: branches,
#      tags, stashes, worktree HEADs; cached per ref state). Anything found -> the command is denied,
#      whatever it is, unless it is purely local git cleanup (status/log/diff/show/reset/restore/rm/
#      branch/stash/rebase/checkout/switch/commit/add/tag ...) with nothing that can talk to a network;
#   5. git add / commit also scan the work tree / index of the repo they run in.
# Not caught: a push from a wrapper script, alias or variable whose name hides git (`bash p.sh`). The
# git hooks (.githooks/pre-push) still run there unless --no-verify is used inside the script, and CI
# scans every pushed commit — but by then it is on GitHub. The real backstop is GitHub push
# protection with a custom pattern (owner's setup steps: README "Phone config guards").
#
# The same file lives in the Dropbox project's .claude/hooks/ and the code repo's .claude/hooks/.
# Plain bash + git + grep + sed + awk (no jq/python).

HOOKDIR="$(cd "$(dirname "$0")" && pwd)"
. "$HOOKDIR/hooklib.sh" || { printf '{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"deny","permissionDecisionReason":"phone-config leak guard: hooklib.sh missing"}}\n'; exit 0; }

deny() {
  local reason="BLOCKED (phone-config leak guard): a phone config snapshot must never reach GitHub - the App-Block repo is public (owner's rule). Found: $1. Snapshots belong in the Dropbox project folder's phone-config/ only. Remove the data (git restore --staged <f>; git rm --cached <f>; rewrite or drop the commit with git reset / git rebase; edit the file) - local git cleanup commands stay allowed. This hook also denies --no-verify and hooksPath overrides."
  printf '{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"deny","permissionDecisionReason":"%s"}}\n' "$(printf '%s' "$reason" | json_escape)"
  exit 0
}

payload="$(cat)"
# Watchdog: if the scans overrun, deny rather than let the hook be killed (a killed hook decides nothing).
if [ -z "${APPBLOCK_LEAK_INNER:-}" ]; then
  out="$(printf '%s' "$payload" | APPBLOCK_LEAK_INNER=1 timeout "${APPBLOCK_LEAK_TIMEOUT:-100}" bash "$0")"
  rc=$?
  [ $rc -eq 124 ] && deny "the leak scan did not finish in ${APPBLOCK_LEAK_TIMEOUT:-100}s, so nothing is known to be safe (retry; if it persists run tools/phone-config/leak-scan.sh unpushed by hand)"
  printf '%s' "$out"
  exit 0
fi
cmd="$(printf '%s' "$payload" | json_get command)"
[ -n "$cmd" ] || exit 0
n="$(printf '%s' "$cmd" | norm_cmd)"
cwd="$(printf '%s' "$payload" | json_get cwd | tr '\\' '/')"
[ -n "$cwd" ] && [ -d "$cwd" ] || cwd="$PWD"

EGRESS_RE='(^|[^a-z0-9_.-])(git|gh|curl|wget|send-pack|invoke-webrequest|invoke-restmethod|iwr|irm|ssh|scp|sftp|rsync|ftp)(\.exe)?([^a-z0-9_-]|$)|https?:/'
printf '%s' "$n" | grep -Eq "$EGRESS_RE" || exit 0

reasons=""
add_reason() { reasons="${reasons}${reasons:+; }$1"; }
GITW='(^|[^a-z0-9_.-])git(\.exe)?([^a-z0-9_-]|$)'
GITCMD='(^|[^a-z0-9_.-])git(\.exe)?([[:space:]][^;&|]*)?[[:space:]]'   # git ... <then a subcommand>

# hookspath_ok <normalized cmd>: 0 when every mention of core.hooksPath is harmless, i.e. each
# command segment that names it is one of:
#   - a read: git config [--local|--global|--show-origin|...] (--get|--get-all|--get-regexp|get) core.hooksPath [re]
#             git config core.hooksPath   (no value)
#   - the one allowed write: git config [--local] [set] core.hooksPath .githooks
#   - a text search (grep/rg/findstr/select-string) with no redirection.
# Everything else that names it is an override: any other value, --unset/--unset-all/--replace-all/--add,
# unset/rename-section/remove-section, --file/--blob/--global/--system on a write, -c core.hooksPath=...,
# or an echo/sed/tee writing it into a config file.
hookspath_ok() {
  printf '%s' "$1" | tr ';&|()' '\n\n\n\n\n' | awk '
    function bad() { fail = 1 }
    !/hookspath/ { next }
    {
      k = split($0, t, /[[:space:]]+/); w = 0; for (i = 1; i <= k; i++) if (t[i] != "") u[++w] = t[i]
      g = 0; for (i = 1; i <= w; i++) if (u[i] ~ /(^|\/)git(\.exe)?$/) { g = i; break }
      if (!g) {   # no git here: only a plain text search may name it
        if (u[1] !~ /^(grep|egrep|fgrep|rg|findstr|select-string|sls)$/ || $0 ~ />/) bad()
        next
      }
      for (i = 1; i < g; i++) if (u[i] ~ /hookspath/) bad()
      # global options up to the subcommand. Case is lowered, so -C <dir> and -c <key=val> both read
      # as -c: a word naming hookspath there is an override; otherwise it is a directory, which may
      # have been split at spaces (quotes are gone), so skip words until "config" or an option.
      for (i = g + 1; i <= w; i++) {
        if (u[i] ~ /hookspath/) { bad(); break }
        if (u[i] == "-c") {
          i++; if (u[i] ~ /hookspath/) { bad(); break }
          while (i + 1 <= w && u[i + 1] != "config" && u[i + 1] !~ /^-/) i++
          continue
        }
        if (u[i] ~ /^-/) continue
        break
      }
      if (fail || i > w) next
      if (u[i] != "config") { bad(); next }
      mode = ""; scope = 0; wflag = 0; np = 0; delete p
      for (i++; i <= w; i++) {
        a = u[i]
        if (a ~ /^--(get|get-all|get-regexp|get-urlmatch)$/) { mode = "read"; continue }
        if (a == "--list" || a == "-l") { mode = "read"; continue }
        if (a ~ /^--(unset|unset-all|replace-all|add|edit|rename-section|remove-section)$/ || a == "-e") { wflag = 1; continue }
        if (a ~ /^--(file|blob|type|default|comment)$/ || a == "-f") { scope = 1; i++; if (u[i] ~ /hookspath/) bad(); continue }
        if (a ~ /^--(global|system|worktree|file=|blob=)/) { scope = 1; continue }
        if (a ~ /^-/) { if (a ~ /hookspath/) bad(); continue }   # --local, --show-origin, --show-scope, -z, --type=...
        p[++np] = a
      }
      # new-style subcommands (git 2.46+)
      if (np && p[1] ~ /^(get|list)$/) { mode = "read"; for (j = 1; j < np; j++) p[j] = p[j + 1]; np-- }
      else if (np && p[1] == "set") { for (j = 1; j < np; j++) p[j] = p[j + 1]; np-- }
      else if (np && p[1] ~ /^(unset|edit|rename-section|remove-section)$/) wflag = 1
      for (j = 2; j <= np; j++) if (p[j] ~ /hookspath/) bad()        # named as a value: suspicious
      if (wflag) { bad(); next }
      if (np == 0 || p[1] !~ /hookspath/) next
      if (mode == "read") next                                        # --get core.hookspath [value-regex]
      if (np == 1) next                                               # git config core.hookspath (a read)
      if (np == 2 && p[2] == ".githooks" && !scope) next              # the one allowed write
      bad()
    }
    END { exit fail }'
}

# ---- 1. bypasses
if printf '%s' "$n" | grep -Eq "$GITW"; then
  printf '%s' "$n" | grep -q 'no-verify' && add_reason "--no-verify skips the repo's leak hooks; not allowed"
  printf '%s' "$n" | grep -q 'hookspath' && ! hookspath_ok "$n" \
    && add_reason "overriding core.hooksPath disables the repo's leak hooks; only 'git config core.hooksPath .githooks' is allowed"
  printf '%s' "$n" | grep -Eq 'git_config_(count|parameters|key|value|global|system|nosystem)|--config-env' \
    && add_reason "GIT_CONFIG_* / --config-env can override hooks; not allowed"
  printf '%s' "$n" | grep -Eq "$GITCMD"'commit[[:space:]]([^;&|]*[[:space:]])?-[a-z]*n[a-z]*([[:space:]]|$)' \
    && add_reason "'git commit -n' is --no-verify; not allowed"
  printf '%s' "$n" | grep -Eq '(^|[^a-z0-9_-])send-pack([^a-z0-9_-]|$)' && add_reason "git send-pack skips pre-push hooks; use git push"
fi

# ---- scanner lookup: the repo's own, a sibling worktree's, this hook's checkout's
scanner_for() {   # <repo toplevel>
  local t="$1" w
  [ -f "$t/tools/phone-config/leak-scan.sh" ] && { echo "$t/tools/phone-config/leak-scan.sh"; return; }
  while IFS= read -r w; do
    [ -f "$w/tools/phone-config/leak-scan.sh" ] && { echo "$w/tools/phone-config/leak-scan.sh"; return; }
  done < <(git -C "$t" worktree list --porcelain 2>/dev/null | sed -n 's/^worktree //p')
  [ -f "$HOOKDIR/../../tools/phone-config/leak-scan.sh" ] && echo "$HOOKDIR/../../tools/phone-config/leak-scan.sh"
}
MK_RE='appblock[-_ ]?phone[-_ ]?config[-_ ]?snapshot'
run_scan() {      # run_scan <toplevel> <mode> [args]: scanner, or a minimal built-in when none exists
  local t="$1" s out; shift
  s="$(scanner_for "$t")"
  if [ -n "$s" ]; then
    out="$(cd "$t" && timeout 60 bash "$s" "$@" 2>&1 >/dev/null)"
    case $? in
      0) return 0 ;;
      124) add_reason "leak-scan $1 timed out in $t" ;;
      *) add_reason "$(printf '%s' "$out" | grep -v REFUSED | tr '\n' ' ' | head -c 500) [leak-scan $1 in $t]" ;;
    esac
    return 1
  fi
  # built-in fallback: marker anywhere in unpushed patches/messages, or a phone-config path
  case "$1" in
    unpushed) out="$(cd "$t" && git log -p -a --format='%B' --all --not --remotes=origin 2>/dev/null | tr -d '\000' | grep -Eic "$MK_RE")"
              [ "${out:-0}" -gt 0 ] && { add_reason "unpushed commits in $t contain the snapshot marker"; return 1; } ;;
    staged)   (cd "$t" && git grep --cached -I -i -q -E "$MK_RE") && { add_reason "staged content in $t contains the snapshot marker"; return 1; } ;;
  esac
  return 0
}

# ---- 2. the command text
tmpf="$(mktemp)"; trap 'rm -f "$tmpf"' EXIT
printf '%s' "$cmd" > "$tmpf"
LC_ALL=C tr -d '\000' < "$tmpf" | tr 'A-Z' 'a-z' | grep -Eq "$MK_RE|(^|[^a-z0-9_])target [a-z0-9_.:-]+ (enabled=[01] mode=|caps weekday=[0-9]|allowed (mon|tue|wed|thu|fri|sat|sun|any-time))|blob=durable[0-9]" \
  && add_reason "the command text itself contains phone config data"

# ---- 3. files the command names (gh --body-file f, gh gist create f, curl -d @f, -F x=@f, < f)
files=()
while IFS= read -r tok; do
  tok="${tok#@}"; tok="${tok#*=@}"; tok="${tok#*=}"; tok="${tok#@}"
  [ -n "$tok" ] || continue
  case "$tok" in /*|[A-Za-z]:/*) f="$tok" ;; *) f="$cwd/$tok" ;; esac
  [ -f "$f" ] && files+=("$f")
  # A phone-config folder (the tooling's own tools/phone-config/ excepted), or a snapshot-like file
  # name anywhere (including inside tools/phone-config/).
  printf '%s\n' "$tok" | tr 'A-Z' 'a-z' | sed -E 's#(^|/)tools/phone-config(/|$)#\1tools/x\2#g' \
    | grep -Eq '(^|/)phone[-_ ]?config(/|$)|(^|/)latest\.txt$|(^|/)[^/]*snapshot[^/]*\.txt$|(^|/)install-check-[^/]*\.txt$|(^|/)\.pending-install$' \
    && add_reason "the command names a phone-config path: $tok"
done < <(printf '%s' "$cmd" | tr '\\' '/' | tr '\n\t;|&()<>' '        ' \
          | grep -Eo '"[^"]*"|'"'"'[^'"'"']*'"'"'|[^ "'"'"']+' | tr -d '"'"'")

# ---- 4/5. repos
dirs=()
cur="$cwd"   # follows cd / pushd / Set-Location in order, so `cd a && cd b` means a/b
add_dir() { local d="$1"; [ -n "$d" ] || return; d="$(printf '%s' "$d" | tr '\\' '/')"; case "$d" in /*|[A-Za-z]:/*) ;; *) d="$cur/$d" ;; esac; dirs+=("$d"); last="$d"; }
add_dir "$cwd"
while IFS= read -r m; do
  kw="$(printf '%s' "$m" | sed -E 's/^([^[:space:]=]+).*/\1/' | tr 'A-Z' 'a-z')"
  d="$(printf '%s' "$m" | sed -E 's/^[^[:space:]=]+[[:space:]=]+//' | tr -d '"'"'")"
  add_dir "$d"
  case "$kw" in cd|pushd|set-location) cur="$last" ;; esac
done < <(printf '%s' "$cmd" | tr '\n' ' ' \
  | grep -Eio '(^|[[:space:];&|(])(-C|cd|pushd|set-location|--git-dir|--work-tree|git_dir|git_work_tree)[[:space:]=]+("[^"]*"|'"'"'[^'"'"']*'"'"'|[^ ;&|]+)' \
  | sed -E 's/^[[:space:];&|(]+//')
ncmd=${#dirs[@]}   # dirs[0..ncmd) are where this command runs; the rest are the known clones
while IFS= read -r d; do add_dir "$d"; done < <(known_repos)

tops=(); seen=" "; before_repos="$reasons"; idx=-1
for d in "${dirs[@]}"; do
  idx=$((idx + 1))
  [ -f "$d" ] && d="$(dirname "$d")"
  [ -d "$d" ] || continue
  t="$(cd "$d" 2>/dev/null && env -u GIT_DIR -u GIT_WORK_TREE git rev-parse --show-toplevel 2>/dev/null)"
  if [ -z "$t" ]; then  # a bare/.git dir: use its common dir as identity, no worktree scans
    c="$(cd "$d" 2>/dev/null && git rev-parse --absolute-git-dir 2>/dev/null)" || continue
    t="$c"
  fi
  c="$(cd "$t" && git rev-parse --path-format=absolute --git-common-dir 2>/dev/null)"
  [ -n "$c" ] || continue
  # target repo(s) of add/commit: where the command runs (each worktree has its own index)
  [ $idx -lt $ncmd ] && tops+=("$t")
  case "$seen" in *" $c "*) continue ;; esac
  seen="$seen$c "
  run_scan "$t" unpushed || unpushed_leak=1
done

# Local cleanup is allowed even while a leak sits in an unpushed commit (so it can be removed).
local_safe() {
  printf '%s' "$n" | grep -Eq '(^|[^a-z0-9_-])(gh|curl|wget|push|send-pack|fetch|pull|remote|clone|ssh|scp|sftp|rsync|ftp|iwr|irm|invoke-webrequest|invoke-restmethod|bundle|archive|format-patch|request-pull|daemon|submodule|credential|alias|exec|config|bash|sh|pwsh|powershell|python|node)([^a-z0-9_-]|$)|https?:/|--exec|[[:space:]]-x([[:space:]]|$)' && return 1
  # Case kept (-C is a directory, -c is config). After -C, a path may have been split at spaces
  # (quotes are gone): skip words until a safe subcommand or an option.
  printf '%s' "$cmd" | norm_cmd -k | tr ';&|()' '\n\n\n\n\n' | awk '
    function safe(w) { return w ~ /^(status|log|diff|show|reset|restore|rm|branch|stash|rebase|checkout|switch|rev-parse|rev-list|ls-files|grep|reflog|cat-file|add|commit|tag|worktree|merge-base|blame|shortlog|describe)$/ }
    { k = split($0, t, /[[:space:]]+/); i = 1
      for (; i <= k; i++) if (tolower(t[i]) ~ /(^|\/)git(\.exe)?$/) break
      if (i > k) next
      for (i++; i <= k; i++) {
        if (t[i] == "") continue
        if (t[i] == "-C") { i++; while (i + 1 <= k && !safe(t[i + 1]) && t[i + 1] !~ /^-/) i++; continue }
        if (t[i] ~ /^--(git-dir|work-tree)=/ || t[i] == "--no-pager" || t[i] == "-P") continue
        if (t[i] ~ /^-/) { bad = 1; break }
        if (!safe(t[i])) bad = 1
        break
      }
      if (i > k) bad = 1 }
    END { exit bad }'
}
if [ "${unpushed_leak:-0}" = 1 ] && local_safe; then
  reasons="$before_repos"   # cleanup allowed; the unpushed leak blocks the next non-local command
fi

# add / commit: the work tree / index of the repo(s) they run in (cwd and -C / cd targets only)
if printf '%s' "$n" | grep -Eq "$GITCMD"'(add|commit|stage)([[:space:]]|$)'; then
  for t in "${tops[@]}"; do
    [ -d "$t/.git" ] || [ -f "$t/.git" ] || continue
    if printf '%s' "$n" | grep -Eq '[[:space:]](add|stage)([[:space:]]|$)'; then run_scan "$t" worktree; run_scan "$t" staged; fi
    if printf '%s' "$n" | grep -Eq '[[:space:]]commit([[:space:]]|$)'; then
      run_scan "$t" staged
      printf '%s' "$n" | grep -Eq '[[:space:]]commit[[:space:]]([^;&|]*[[:space:]])?(-a|--all|-[a-z]*a[a-z]*)([[:space:]]|$)' && run_scan "$t" worktree
    fi
  done
fi
if [ ${#files[@]} -gt 0 ]; then
  s="$(scanner_for "${tops[0]:-.}")"
  if [ -n "$s" ]; then
    out="$(timeout 30 bash "$s" files "${files[@]}" 2>&1 >/dev/null)" || add_reason "$(printf '%s' "$out" | grep -v REFUSED | tr '\n' ' ' | head -c 300)"
  else
    for f in "${files[@]}"; do LC_ALL=C tr -d '\000' < "$f" | grep -Eiq "$MK_RE" && add_reason "file $f contains the snapshot marker"; done
  fi
fi

[ -z "$reasons" ] && exit 0
deny "$reasons"
