#!/usr/bin/env bash
# Phone-config leak scanner — the one implementation behind every "never on GitHub" guard:
#   .githooks/pre-commit  → leak-scan.sh staged
#   .githooks/pre-push    → leak-scan.sh push   (pre-push stdin passed through)
#   CI (.github/workflows/ci.yml) → leak-scan.sh tree
#   Claude hook (.claude/hooks/guard-phone-config-leak.sh) → leak-scan.sh staged|worktree|unpushed
#
# A phone config snapshot (tools/phone-config/snapshot.sh) holds the owner's real hours and the
# private website blocklist. This repo is PUBLIC. A snapshot is recognised two ways:
#   1. content: its first-line marker (assembled below from parts, so this file never holds it whole
#      and the scanner does not trip on itself);
#   2. path: anything under a `phone-config/` directory except this tooling's own `tools/phone-config/`,
#      and any `*.snapshot.txt`.
#
# Exit 0 = clean, 1 = leak found (offending paths on stderr), 2 = usage error.
# Plain bash + git + grep: runs in Git Bash on Windows and on the CI's Ubuntu.

set -u
MARKER="APPBLOCK-PHONE-""CONFIG-SNAPSHOT"
mode="${1:-}"

# Paths (one per line on stdin) that are forbidden whatever they contain.
bad_paths() {
  grep -E '(^|/)phone-config/|\.snapshot\.txt$|(^|/)phone-config-[^/]*\.txt$' | grep -Ev '^tools/phone-config/' || true
}

found=0
report() { printf 'phone-config leak guard: %s\n' "$1" >&2; found=1; }

case "$mode" in
  staged)
    # Everything in the index (not just the diff): a snapshot staged in any form is refused.
    paths="$(git diff --cached --name-only --diff-filter=ACMR | bad_paths)"
    [ -n "$paths" ] && report "staged path(s) under phone-config/ or *.snapshot.txt:
$paths"
    hits="$(git grep --cached -I -l -F "$MARKER" 2>/dev/null || true)"
    [ -n "$hits" ] && report "staged file(s) contain the phone-config snapshot marker:
$hits"
    ;;
  worktree)
    # What a `git add -A` would pick up: tracked changes + untracked, non-ignored files.
    paths="$( { git diff --name-only; git ls-files -o --exclude-standard; } | bad_paths)"
    [ -n "$paths" ] && report "unstaged path(s) under phone-config/ or *.snapshot.txt:
$paths"
    hits="$( { git grep -I -l -F "$MARKER" 2>/dev/null; git ls-files -o --exclude-standard -z | xargs -0 -r grep -I -l -F "$MARKER" 2>/dev/null; } | sort -u || true)"
    [ -n "$hits" ] && report "working-tree file(s) contain the phone-config snapshot marker:
$hits"
    ;;
  tree)
    # CI: the checked-out tree.
    paths="$(git ls-files | bad_paths)"
    [ -n "$paths" ] && report "tracked path(s) under phone-config/ or *.snapshot.txt:
$paths"
    hits="$(git grep -I -l -F "$MARKER" 2>/dev/null || true)"
    [ -n "$hits" ] && report "tracked file(s) contain the phone-config snapshot marker:
$hits"
    ;;
  range)
    # leak-scan.sh range <rev-list args...>: every commit in the range, full patches — a snapshot
    # added and then deleted in a later commit still sits in history once pushed.
    shift
    [ "$#" -gt 0 ] || { echo "usage: leak-scan.sh range <rev-list args>" >&2; exit 2; }
    paths="$(git log --format= --name-only "$@" 2>/dev/null | sort -u | bad_paths)"
    [ -n "$paths" ] && report "commit(s) to push touch path(s) under phone-config/ or *.snapshot.txt:
$paths"
    if git log -p --format='commit %H' "$@" 2>/dev/null | grep -q -F "$MARKER"; then
      report "commit(s) to push contain the phone-config snapshot marker (in some commit's patch)"
    fi
    ;;
  push)
    # git pre-push stdin: "<local ref> <local sha> <remote ref> <remote sha>" per line.
    remote="${2:-origin}"
    zero="0000000000000000000000000000000000000000"
    while read -r _lref lsha _rref rsha; do
      [ -z "${lsha:-}" ] && continue
      [ "$lsha" = "$zero" ] && continue          # deleting a remote branch pushes no content
      if [ "$rsha" != "$zero" ] && git cat-file -e "$rsha" 2>/dev/null; then
        bash "$0" range "$rsha..$lsha" || found=1
      else
        bash "$0" range "$lsha" --not --remotes="$remote" || found=1
      fi
    done
    ;;
  unpushed)
    # Every local commit no remote has yet — what any `git push` could send.
    bash "$0" range HEAD --branches --not --remotes || found=1
    ;;
  *)
    echo "usage: leak-scan.sh staged|worktree|tree|unpushed|push [remote]|range <rev-list args>" >&2
    exit 2
    ;;
esac

if [ "$found" -ne 0 ]; then
  echo "phone-config leak guard: REFUSED. Phone config snapshots belong in the Dropbox project folder only (this repo is public)." >&2
  exit 1
fi
exit 0
