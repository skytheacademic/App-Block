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

# Prints <Dropbox>/phone-config, creating it; fails (returns 4, message on stderr) if there is no
# Dropbox folder or the target sits inside a git work tree — a snapshot must never land in a repo.
phone_config_dir() {
  local d out
  d="$(find_dropbox)"
  if [ -z "$d" ] || [ ! -d "$d" ]; then echo "no Dropbox project folder (set APPBLOCK_DROPBOX)" >&2; return 4; fi
  if git -C "$d" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    echo "refusing to write: '$d' is inside a git work tree" >&2; return 4
  fi
  out="$d/phone-config"
  mkdir -p "$out" || { echo "cannot create $out" >&2; return 4; }
  if git -C "$out" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    echo "refusing to write: '$out' is inside a git work tree" >&2; return 4
  fi
  echo "$out"
}

# save_snapshot <file with snapshot text>: logs it as phone-config/YYYY-MM-DD_HHMM.txt + latest.txt,
# prints the dated path. Returns 4 when there is no safe place to write.
save_snapshot() {
  local src="$1" out file
  out="$(phone_config_dir)" || return 4
  file="$out/$(date +%Y-%m-%d_%H%M).txt"
  [ -e "$file" ] && file="$out/$(date +%Y-%m-%d_%H%M%S).txt"
  cp "$src" "$file" || { echo "cannot write $file" >&2; return 4; }
  cp "$file" "$out/latest.txt" || { echo "cannot write $out/latest.txt" >&2; return 4; }
  echo "$file"
}
