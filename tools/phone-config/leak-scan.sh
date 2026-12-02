#!/usr/bin/env bash
# Phone-config leak scanner — the one implementation behind every "never on GitHub" guard:
#   .githooks/pre-commit  → leak-scan.sh staged
#   .githooks/commit-msg  → leak-scan.sh msgfile <file>
#   .githooks/pre-push    → leak-scan.sh push <remote>   (pre-push stdin passed through)
#   CI (.github/workflows/ci.yml) → leak-scan.sh tree, then leak-scan.sh range <before>..<sha>
#   Claude hook (.claude/hooks/guard-phone-config-leak.sh) → staged | worktree | unpushed | files <f>...
#
# A phone config snapshot (tools/phone-config/snapshot.sh) holds the owner's real hours and the
# private website blocklist. This repo is PUBLIC. BEST EFFORT, not a proof — it recognises:
#   1. the snapshot marker, any case, with -, _, space or nothing between its words (everywhere);
#   2. snapshot-shaped content: `target <key> allowed MON ...` / `... enabled=1 mode=` / `... caps
#      weekday=`, `stored.version=`, `exceptionWindowMinutes=`, `build.rulesVersion=`, the blob line (`blob=` + codec tag),
#      and the codec's blob shape (codec tag, version, window, pipe-separated) — except in the few source files that define
#      or test that format (ALLOW_SHAPES below; the marker is still forbidden there);
#   3. paths: anything with phone-config / phone_config / phoneconfig in it (any case) except this
#      tooling's own files (ALLOW_PATHS), any snapshot*.txt / *.snapshot.txt, latest.txt,
#      install-check-*.txt, .pending-install;
#   in text, UTF-16 (NUL bytes dropped), gzip (.gz and gzip magic) and zip/jar (via unzip) content,
#   commit messages and annotated tag messages.
# Not recognised: a snapshot re-encoded some other way (base64, encrypted, a reworded paraphrase).
# The only real backstop is GitHub push protection with a custom pattern — see the README.
#
# Reports never print the matched content (CI logs of a public repo are public) — paths, commits
# and signature names only.
#
# Exit 0 = clean, 1 = leak found (details on stderr), 2 = usage error / scan could not run.
# Plain bash + git + grep + awk (+ gzip, unzip when present): Git Bash on Windows, the CI's Ubuntu.

set -u
export LC_ALL=C
SELF="$0"
mode="${1:-}"

# Regexes (ERE, matched on lower-cased text). Written so no line of this file matches them.
MARKER_RE='appblock[-_ ]?phone[-_ ]?config[-_ ]?snapshot'
SHAPE_RE='(^|[^a-z0-9_])target [a-z0-9_.:-]+ (enabled=[01] mode=|caps weekday=[0-9]|allowed (mon|tue|wed|thu|fri|sat|sun|any-time))|(^|[^a-z0-9_.])(stored\.version=([0-9]|none|unreadable)|exceptionwindowminutes=[0-9]|build\.rulesversion=[0-9])|blob=durable[0-9]|durable[0-9]+\|[0-9]+\|[0-9]+\|'
# Files that define or test the snapshot format: shape signatures are expected there.
ALLOW_SHAPES='^(app/src/main/java/com/appblock/engine/(ConfigSnapshot|EngineCodec)\.kt|app/src/test/java/com/appblock/engine/(ConfigSnapshotTest|DurableCodecTest)\.kt|app/src/test/java/com/appblock/desk/InstallPrediction(Test)?\.kt)$'
# This tooling's own files: the only paths allowed to carry "phone-config" in their name.
ALLOW_PATHS='^(tools/phone-config/(README\.md|install-check\.sh|leak-scan\.sh|lib\.sh|snapshot\.sh|tests/(common|test-install|test-leak|run-all)\.sh)|\.claude/hooks/guard-phone-config-leak\.sh)$'
BAD_PATH_RE='phone[-_ ]?config|(^|/)[^/]*snapshot[^/]*\.txt$|(^|/)latest\.txt$|(^|/)install-check-[^/]*\.txt$|(^|/)\.pending-install$'
# Outside the repo (absolute paths of files about to be uploaded) only a whole phone-config folder
# counts, so a checkout folder such as .../phone-config-check-x/ does not.
FILE_PATH_RE='(^|/)phone[-_ ]?config(/|$)|(^|/)[^/]*snapshot[^/]*\.txt$|(^|/)latest\.txt$|(^|/)install-check-[^/]*\.txt$|(^|/)\.pending-install$'
export MARKER_RE SHAPE_RE ALLOW_PATHS BAD_PATH_RE   # awk reads them from ENVIRON (awk -v would eat their backslashes)

found=0
report() { printf 'phone-config leak guard: %s\n' "$1" >&2; found=1; }

bad_paths() {   # stdin: paths; prints the forbidden ones (one awk, no per-path processes)
  awk 'length($0) && $0 !~ ENVIRON["ALLOW_PATHS"] && tolower($0) ~ ENVIRON["BAD_PATH_RE"]'
}

# sigs <path>: stdin = raw bytes of one file; prints "marker" and/or "shape" for what it finds.
# Decodes gzip / zip first, drops NULs (UTF-16), lower-cases.
sigs() {
  local path="$1" tmp head
  tmp="$(mktemp)"; cat > "$tmp"
  head="$(head -c 4 "$tmp" | od -An -tx1 | tr -d ' \n')"
  case "$head" in
    1f8b*) gzip -dc < "$tmp" 2>/dev/null > "$tmp.d" ;;
    504b0304*) if command -v unzip >/dev/null 2>&1; then unzip -p "$tmp" 2>/dev/null > "$tmp.d"; else cp "$tmp" "$tmp.d"; fi ;;
    *) cp "$tmp" "$tmp.d" ;;
  esac
  [ -s "$tmp.d" ] || cp "$tmp" "$tmp.d"
  tr -d '\000' < "$tmp.d" | tr 'A-Z' 'a-z' > "$tmp.t"
  grep -aEq "$MARKER_RE" "$tmp.t" && echo marker
  if ! printf '%s\n' "$path" | grep -Eq "$ALLOW_SHAPES"; then grep -aEq "$SHAPE_RE" "$tmp.t" && echo shape; fi
  rm -f "$tmp" "$tmp.d" "$tmp.t"
}
scan_one() {    # scan_one <label> <path>  (stdin = content)
  local s; s="$(sigs "$2" | tr '\n' '+')"
  [ -n "$s" ] && report "$1: $2 (${s%+})"
}

# Text grep over git's view (fast), binaries one by one through sigs.
scan_index_or_tree() {   # <staged|tree>
  local cached=() p
  [ "$1" = staged ] && cached=(--cached)
  while IFS= read -r p; do [ -n "$p" ] && report "marker in $1 file: $p"; done \
    < <(git grep "${cached[@]}" -I -i -l -E "$MARKER_RE" 2>/dev/null)
  while IFS= read -r p; do [ -n "$p" ] && report "snapshot-shaped content in $1 file: $p"; done \
    < <(git grep "${cached[@]}" -I -i -l -E "$SHAPE_RE" 2>/dev/null | grep -Ev "$ALLOW_SHAPES")
  # binaries (git's i/-text): UTF-16, gzip, zip
  while IFS= read -r p; do
    [ -n "$p" ] || continue
    scan_one "binary $1 file" "$p" < <(git show ":$p" 2>/dev/null || git cat-file blob "HEAD:$p" 2>/dev/null)
  done < <(git ls-files "${cached[@]}" --eol 2>/dev/null | awk '$1 == "i/-text" { sub(/^[^\t]*\t/, ""); print }' \
           | if [ "$1" = staged ]; then grep -Fx -f <(git diff --cached --name-only --diff-filter=ACMR; echo /dev/null/none) || true; else cat; fi)
}

scan_range() {   # rev-list args: commits, messages, paths, patches, binary blobs
  local p sha
  git rev-list "$@" >/dev/null 2>&1 || { echo "phone-config leak guard: cannot read range '$*'" >&2; found=2; return; }
  # paths
  p="$(git log -m --format= --name-only "$@" 2>/dev/null | sort -u | bad_paths)"
  [ -n "$p" ] && report "commit(s) touch forbidden path(s):
$p"
  # (-m: merges and stashes are diffed against every parent, so a merge cannot hide content)
  # messages (%B), commit by commit
  git log --format='@@appblock-leak-scan-commit %H%n%B' "$@" 2>/dev/null | tr -d '\000' | tr 'A-Z' 'a-z' \
    | awk '
        /^@@appblock-leak-scan-commit [0-9a-f]+$/ { c = $2; next }
        $0 ~ ENVIRON["MARKER_RE"] { hit["marker in the message of commit " c] = 1; next }
        $0 ~ ENVIRON["SHAPE_RE"] { hit["snapshot-shaped line in the message of commit " c] = 1 }
        END { for (h in hit) print h }' | sort -u > "$tmpd/msg"
  while IFS= read -r l; do [ -n "$l" ] && report "$l"; done < "$tmpd/msg"
  # patches, as text (-a: binaries too), NULs dropped (UTF-16): added lines only, per file
  git log -m -p -a --no-color --no-ext-diff --no-textconv --format='commit %H' "$@" 2>/dev/null | tr -d '\000' | tr 'A-Z' 'a-z' \
    | LS_A="$(printf "%s" "$ALLOW_SHAPES" | tr "A-Z" "a-z")" awk '
        /^commit [0-9a-f]+$/ { c = $2; next }
        /^diff --git / { f = $0; sub(/^diff --git a\/.* b\//, "", f); next }
        /^\+\+\+ / { next }
        /^\+/ { l = substr($0, 2)
                if (l ~ ENVIRON["MARKER_RE"]) hit[c " " f " (marker)"] = 1
                else if (l ~ ENVIRON["SHAPE_RE"] && f !~ ENVIRON["LS_A"]) hit[c " " f " (shape)"] = 1 }
        END { for (h in hit) print h }' | sort -u > "$tmpd/patch"
  while IFS= read -r l; do [ -n "$l" ] && report "commit ${l%% *} adds $(printf '%s' "${l#* }")"; done < "$tmpd/patch"
  # compressed blobs (gzip / zip) added in the range: decompress and scan
  git log -m --raw --no-abbrev --format= "$@" 2>/dev/null | awk -F'\t' '$1 ~ /^:/ { split($1, a, " "); print a[4] "\t" $NF }' | sort -u \
    | while IFS="$(printf '\t')" read -r sha p; do
        case "$sha" in 0000000000000000000000000000000000000000) continue ;; esac
        h="$(git cat-file blob "$sha" 2>/dev/null | head -c 4 | od -An -tx1 | tr -d ' \n')"
        case "$h" in 1f8b*|504b0304*) git cat-file blob "$sha" | scan_one "compressed file in a commit" "$p" ;; esac
      done 2> "$tmpd/zipr"
  [ -s "$tmpd/zipr" ] && { cat "$tmpd/zipr" >&2; found=1; }
}

scan_tag_messages() {   # annotated tags among the given objects (or all local tags)
  local o t
  for o in "$@"; do
    t="$(git cat-file -t "$o" 2>/dev/null)"
    [ "$t" = tag ] || continue
    git cat-file tag "$o" | tr 'A-Z' 'a-z' > "$tmpd/tag"
    if grep -aEq "$MARKER_RE" "$tmpd/tag"; then report "marker in annotated tag $o"
    elif grep -aEq "$SHAPE_RE" "$tmpd/tag"; then report "snapshot-shaped line in annotated tag $o"; fi
  done
}

tmpd="$(mktemp -d)"
trap 'rm -rf "$tmpd"' EXIT

case "$mode" in
  staged)
    p="$(git diff --cached --name-only --diff-filter=ACMR | bad_paths)"
    [ -n "$p" ] && report "staged forbidden path(s):
$p"
    scan_index_or_tree staged
    ;;
  worktree)
    # What a `git add -A` would pick up: tracked changes + untracked, non-ignored files.
    p="$( { git diff --name-only; git ls-files -o --exclude-standard; } | bad_paths)"
    [ -n "$p" ] && report "unstaged forbidden path(s):
$p"
    top="$(git rev-parse --show-toplevel)" || exit 2
    while IFS= read -r f; do
      [ -f "$top/$f" ] || continue
      scan_one "working-tree file" "$f" < "$top/$f"
    done < <( { git diff --name-only; git ls-files -o --exclude-standard; } | sort -u)
    ;;
  tree)
    p="$(git ls-files | bad_paths)"
    [ -n "$p" ] && report "tracked forbidden path(s):
$p"
    scan_index_or_tree tree
    ;;
  range)
    shift
    [ "$#" -gt 0 ] || { echo "usage: leak-scan.sh range <rev-list args>" >&2; exit 2; }
    scan_range "$@"
    ;;
  ci)
    # leak-scan.sh ci <before> <sha>: the commits a push brought. A new branch (zero/empty/unknown
    # <before>) is scanned against every other remote branch, or in full when there is none.
    before="${2:-}"; sha="${3:-HEAD}"
    if [ -n "$before" ] && ! printf '%s' "$before" | grep -q '^0*$' && git cat-file -e "$before^{commit}" 2>/dev/null; then
      scan_range "$before..$sha"
    else
      others="$(git for-each-ref --format='%(refname)' refs/remotes/origin | grep -v '/HEAD$' \
        | while read -r r; do [ "$(git rev-parse "$r")" = "$(git rev-parse "$sha")" ] || echo "^$r"; done)"
      # shellcheck disable=SC2086
      scan_range "$sha" $others
    fi
    scan_tag_messages $(git for-each-ref --format='%(objectname)' refs/tags)
    ;;
  push)
    # git pre-push stdin: "<local ref> <local sha> <remote ref> <remote sha>" per line.
    remote="${2:-origin}"
    zero="0000000000000000000000000000000000000000"
    while read -r _lref lsha _rref rsha; do
      [ -z "${lsha:-}" ] && continue
      [ "$lsha" = "$zero" ] && continue          # deleting a remote branch pushes no content
      scan_tag_messages "$lsha"
      if [ "$rsha" != "$zero" ] && git cat-file -e "$rsha" 2>/dev/null; then
        scan_range "$rsha..$lsha"
      else
        scan_range "$lsha" --not --remotes="$remote"
      fi
    done
    ;;
  unpushed)
    # Everything local that origin does not have: all branches, tags, stashes, other remotes' refs,
    # every worktree's HEAD. Cached per ref state (in the git dir, never committed): a clean answer
    # for the same refs and the same scanner is reused, so the Claude hook can run this on every
    # git/gh command.
    gd="$(git rev-parse --git-common-dir 2>/dev/null)" || exit 2
    fp="$( { git hash-object "$SELF"; git for-each-ref --format='%(objectname) %(refname)'; git worktree list --porcelain 2>/dev/null | grep '^HEAD '; } | git hash-object --stdin)"
    [ -f "$gd/appblock-leak-scan.clean" ] && [ "$(cat "$gd/appblock-leak-scan.clean")" = "$fp" ] && exit 0
    heads="$(git worktree list --porcelain 2>/dev/null | sed -n 's/^HEAD //p')"
    if [ -n "$(git rev-list -n1 --all $heads --not --remotes=origin 2>/dev/null)" ]; then
      # shellcheck disable=SC2086
      scan_range --all $heads --not --remotes=origin
    fi
    scan_tag_messages $(git for-each-ref --format='%(objectname)' refs/tags)
    [ "$found" -eq 0 ] && printf '%s' "$fp" > "$gd/appblock-leak-scan.clean" 2>/dev/null
    ;;
  msgfile)
    [ -f "${2:-}" ] || { echo "usage: leak-scan.sh msgfile <file>" >&2; exit 2; }
    s="$(sigs commit-message < "$2" | tr '\n' '+')"
    [ -n "$s" ] && report "the commit message contains phone-config data (${s%+})"
    ;;
  files)
    # leak-scan.sh files <path>...: plain files about to leave the machine some other way
    # (gh --body-file, gh gist create, curl -d @file). Paths are checked too.
    shift
    for f in "$@"; do
      p="$(printf '%s\n' "$f" | tr '\\' '/' | tr 'A-Z' 'a-z' | grep -E "$FILE_PATH_RE")"
      [ -n "$p" ] && report "forbidden path: $f"
      [ -f "$f" ] && scan_one "file" "$f" < "$f"
    done
    ;;
  text)
    # leak-scan.sh text: stdin = some text (e.g. a command line), no path exemptions.
    s="$(sigs "-" | tr '\n' '+')"
    [ -n "$s" ] && report "the text contains phone-config data (${s%+})"
    ;;
  *)
    echo "usage: leak-scan.sh staged|worktree|tree|unpushed|push [remote]|range <rev-list args>|ci <before> <sha>|msgfile <f>|files <f>...|text" >&2
    exit 2
    ;;
esac

if [ "$found" -eq 2 ]; then echo "phone-config leak guard: could not scan; REFUSED to be safe." >&2; exit 2; fi
if [ "$found" -ne 0 ]; then
  echo "phone-config leak guard: REFUSED. Phone config snapshots belong in the Dropbox project folder only (this repo is public)." >&2
  exit 1
fi
exit 0
