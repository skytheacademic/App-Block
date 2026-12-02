#!/usr/bin/env bash
# Shared by snapshot.sh and install-check.sh. Sourced, not run.

MARKER="APPBLOCK-PHONE-""CONFIG-SNAPSHOT"

# The Dropbox project folder: $APPBLOCK_DROPBOX, else the first candidate holding CLAUDE.md.
find_dropbox() {
  if [ -n "${APPBLOCK_DROPBOX:-}" ]; then echo "$APPBLOCK_DROPBOX"; return; fi
  local rel="GSS Lab Dropbox/Sky Kunkel/Agent authorized projects/App-block" c
  for c in "C:/Users/adamk/$rel" "/c/Users/adamk/$rel" "Z:/$rel" "/z/$rel" "Z:/Dropbox/$rel" "/z/Dropbox/$rel" \
           "${USERPROFILE:-$HOME}/$rel" "$HOME/$rel" "$HOME/Dropbox/$rel"; do
    [ -f "$c/CLAUDE.md" ] && { echo "$c"; return; }
  done
}

# in_git_tree <dir>: 0 if <dir> is (or may be) inside a git work tree or a git dir — FAIL CLOSED.
# Two independent checks: walk up looking for a `.git` entry (no git needed), then ask git with the
# environment that could hide a repo cleared (GIT_DIR, GIT_WORK_TREE, GIT_CEILING_DIRECTORIES, ...).
# Only git's own "not a git repository" answer counts as "not in a repo"; git missing, or any other
# error, counts as "in a repo" (returns 0), so the caller refuses to write.
in_git_tree() {
  local d err
  d="$(cd "$1" 2>/dev/null && pwd -P)" || return 0
  local p="$d" parent
  while :; do
    [ -e "$p/.git" ] && return 0
    parent="$(dirname "$p")"
    [ "$parent" = "$p" ] && break
    p="$parent"
  done
  command -v git >/dev/null 2>&1 || return 0
  err="$(cd "$d" && env -u GIT_DIR -u GIT_WORK_TREE -u GIT_CEILING_DIRECTORIES -u GIT_DISCOVERY_ACROSS_FILESYSTEM \
         -u GIT_COMMON_DIR -u GIT_INDEX_FILE git rev-parse --is-inside-work-tree --is-inside-git-dir 2>&1)"
  case $? in
    0) return 0 ;;                                   # inside one (either answer)
  esac
  case "$err" in *"not a git repository"*) return 1 ;; esac
  return 0
}

# Prints <Dropbox>/phone-config, creating it; fails (returns 4, message on stderr) if there is no
# Dropbox folder or the target sits inside a git work tree — a snapshot must never land in a repo.
phone_config_dir() {
  local d out
  d="$(find_dropbox)"
  if [ -z "$d" ] || [ ! -d "$d" ]; then echo "no Dropbox project folder (set APPBLOCK_DROPBOX)" >&2; return 4; fi
  if in_git_tree "$d"; then echo "refusing to write: '$d' is (or may be) inside a git work tree" >&2; return 4; fi
  out="$d/phone-config"
  mkdir -p "$out" || { echo "cannot create $out" >&2; return 4; }
  if in_git_tree "$out"; then echo "refusing to write: '$out' is (or may be) inside a git work tree" >&2; return 4; fi
  echo "$out"
}

# new_file <dir> <prefix> <ext>: creates and prints a file name nobody else has, e.g.
# <dir>/<prefix>2026-12-02_143005-12345-7.txt (time, pid, counter; created with noclobber).
new_file() {
  local dir="$1" pre="$2" ext="$3" stamp n=0 f
  stamp="$(date +%Y-%m-%d_%H%M%S)"
  while [ $n -lt 100 ]; do
    f="$dir/$pre$stamp-$$-$n.$ext"
    if ( set -C; : > "$f" ) 2>/dev/null; then echo "$f"; return 0; fi
    n=$((n + 1))
  done
  echo "cannot create a unique file in $dir" >&2; return 4
}

# save_snapshot <file with snapshot text>: logs it as phone-config/<time>-<pid>-<n>.txt + latest.txt,
# prints the dated path. Returns 4 when there is no safe place to write.
save_snapshot() {
  local src="$1" out file
  out="$(phone_config_dir)" || return 4
  file="$(new_file "$out" "" txt)" || return 4
  cp "$src" "$file" || { echo "cannot write $file" >&2; return 4; }
  cp "$file" "$out/latest.txt" || { echo "cannot write $out/latest.txt" >&2; return 4; }
  echo "$file"
}

# blob_of <snapshot>: the blob, only if there is exactly one blob= line and it is the last line.
blob_of() {
  [ -f "$1" ] || return 1
  [ "$(grep -c '^blob=' "$1")" -eq 1 ] || return 1
  tail -n 1 "$1" | grep -q '^blob=' || return 1
  tail -n 1 "$1" | sed 's/^blob=//'
}

# >>> cmdparse: identical in .claude/hooks/hooklib.sh and tools/phone-config/lib.sh (a test diffs them)
# norm_cmd: stdin = a decoded command; prints ONE line, lower-case, for matching only:
#   line continuations joined (bash `\`, PowerShell backtick, cmd `^`), quotes and backticks and
#   carets removed (so "git", 'adb', `& 'git' push`, a""db all read plainly), tabs -> spaces,
#   newlines and CRs -> " ; " (a new command), backslashes -> "/". `norm_cmd -k` keeps the case.
# Not caught, by design (documented in tools/phone-config/README.md): commands hidden in variables,
# aliases, functions or wrapper scripts.
norm_cmd() {
  awk -v keep="${1:-}" '{ buf = buf $0 "\n" }
    END {
      gsub(/\r/, "", buf)
      gsub(/[\\`^]\n/, "", buf)
      gsub(/["`'"'"'^]/, "", buf)
      gsub(/\t/, " ", buf)
      gsub(/\n/, " ; ", buf)
      gsub(/\\/, "/", buf)
      if (keep == "-k") print buf; else print tolower(buf)
    }'
}

# Install commands (on norm_cmd output). Deliberately broad: a false hit only costs a phone read.
#   adb ... install / install-multiple / install-multi-package (incl. Start-Process adb -ArgumentList install)
#   pm install*, cmd package install* (install-create / -write / -commit too)
#   gradle(w) <task>, any task whose first camel-case part is a prefix of "install" (iR, :app:insRel)
HOOKLIB_ADB_RE='(^|[^a-z0-9_.-])adb(\.exe)?([^a-z0-9_.-][^;&|]*)?[^a-z0-9_-]install(-multiple|-multi-package)?([^a-z0-9_-]|$)'
HOOKLIB_PM_RE='(^|[^a-z0-9_])(pm|cmd[[:space:]]+package)[[:space:]]+install'
# gradle_install_tokens: stdin = raw decoded command; prints each gradle task argument that may be an
# install task (case kept, so the camel-case parts stay visible).
gradle_install_tokens() {
  awk '{ buf = buf $0 "\n" }
    END {
      gsub(/\r/, "", buf); gsub(/[\\`^]\n/, "", buf); gsub(/["`'"'"'^]/, "", buf); gsub(/\\/, "/", buf)
      gsub(/[;&|\n()]/, " ; ", buf); gsub(/[\t,]/, " ", buf)
      n = split(buf, t, / +/); ing = 0
      for (k = 1; k <= n; k++) {
        w = t[k]; if (w == "") continue
        if (w == ";") { ing = 0; continue }
        b = w; sub(/.*\//, "", b); lb = tolower(b)
        if (lb == "gradlew" || lb == "gradlew.bat" || lb == "gradle" || lb == "gradle.bat" || lb == "gradle.exe") { ing = 1; continue }
        if (!ing || w ~ /^-/) continue
        task = w; sub(/^.*:/, "", task)
        if (task !~ /^[A-Za-z][A-Za-z0-9]*$/) continue
        first = substr(task, 1, 1); r = substr(task, 2)
        if (match(r, /[A-Z0-9]/)) first = first substr(r, 1, RSTART - 1); else first = first r
        if (index("install", tolower(first)) == 1) print w
      }
    }'
}
# is_install <decoded command>: 0 if it looks like it installs an APK.
is_install() {
  local n
  n="$(printf '%s' "$1" | norm_cmd)"
  printf '%s' "$n" | grep -Eq "$HOOKLIB_ADB_RE|$HOOKLIB_PM_RE" && return 0
  [ -n "$(printf '%s' "$1" | gradle_install_tokens)" ]
}
# <<< cmdparse
