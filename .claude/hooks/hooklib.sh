#!/usr/bin/env bash
# Shared by the App-Block Claude hooks in this folder. Sourced, not run.
# The same file lives in the Dropbox project's .claude/hooks/ and the code repo's .claude/hooks/.
# Plain bash + awk + sed + tr (Git Bash on Windows, gawk or mawk on Linux). No jq, no python.

# json_get <key>: stdin = the hook's JSON payload; prints the first string value stored under <key>,
# fully JSON-decoded (\n, \t, \", \\, \uXXXX). A real tokenizer, so a key name inside some other
# string never matches. Prints nothing if absent.
HOOKLIB_JSON_GET='
{ buf = buf $0 "\n" }
function hexval(h,   i, c, v) { v = 0; h = tolower(h)
  for (i = 1; i <= length(h); i++) { c = index("0123456789abcdef", substr(h, i, 1)); if (c == 0) return -1; v = v * 16 + c - 1 }
  return v }
END {
  n = length(buf); i = 1; want = 0
  while (i <= n) {
    c = substr(buf, i, 1)
    if (c != "\"") { i++; continue }
    s = ""; i++
    while (i <= n) {
      rest = substr(buf, i); p = match(rest, /["\\]/)
      if (p == 0) { s = s rest; i = n + 1; break }
      s = s substr(rest, 1, p - 1); i += p - 1; c = substr(buf, i, 1)
      if (c == "\"") { i++; break }
      e = substr(buf, i + 1, 1); i += 2
      if (e == "n") s = s "\n"; else if (e == "t") s = s "\t"; else if (e == "r") s = s "\r"
      else if (e == "b" || e == "f") s = s " "
      else if (e == "u") { v = hexval(substr(buf, i, 4)); i += 4; if (v > 0 && v < 128) s = s sprintf("%c", v); else if (v != 0) s = s "?" }
      else s = s e
    }
    if (want) { printf "%s", s; exit }
    j = i; while (j <= n && substr(buf, j, 1) ~ /[ \t\r\n]/) j++
    if (substr(buf, j, 1) == ":") { if (s == key) want = 1; i = j + 1 }
  }
}'
json_get() { awk -v key="$1" "$HOOKLIB_JSON_GET"; }

# json_escape: stdin -> a JSON string body. Every control character is dropped (tabs become spaces,
# newlines become \n), non-ASCII bytes become "?", so the output is always valid JSON.
json_escape() {
  LC_ALL=C tr '\t\200-\377' ' ?' | LC_ALL=C tr -d '\000-\011\013-\037\177' \
    | sed 's/\\/\\\\/g; s/"/\\"/g' | awk 'BEGIN{ORS="\\n"} {print}'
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

# strip_file_heredocs: stdin = decoded command; drops the bodies of heredocs fed to cat/tee (text
# being written to a file, not run). Used by the post-install hook only: the pre-install guard keeps
# them, because `bash <<EOF` does run its body.
strip_file_heredocs() {
  awk '
    skip { t = $0; if (dash) sub(/^\t+/, "", t); if (t == delim) skip = 0; next }
    { print }
    /(^|[^a-zA-Z0-9_])(cat|tee)([^a-zA-Z0-9_]|$)/ && match($0, /<<-?[ \t]*["'"'"']?[A-Za-z_][A-Za-z0-9_]*/) {
      d = substr($0, RSTART, RLENGTH); dash = (d ~ /^<<-/); sub(/^<<-?[ \t]*["'"'"']?/, "", d); delim = d; skip = 1
    }'
}

# The App-Block code checkouts to look in, one per line (deduplicated later by the callers).
# $APPBLOCK_KNOWN_REPOS (newline- or ;-separated) replaces the built-in list — tests use it.
known_repos() {
  if [ -n "${APPBLOCK_KNOWN_REPOS:-}" ]; then printf '%s\n' "$APPBLOCK_KNOWN_REPOS" | tr ';' '\n'; return; fi
  printf '%s\n' "${APPBLOCK_REPO:-}" "${CLAUDE_PROJECT_DIR:-}" \
    "C:/Users/adamk/Documents/GitHub/App-Block" "/c/Users/adamk/Documents/GitHub/App-Block" \
    "Z:/GitHub/App-Block" "/z/GitHub/App-Block"
}
