#!/usr/bin/env bash
# Tests for tools/phone-config/leak-scan.sh, .githooks/ and .claude/hooks/guard-phone-config-leak.sh.
# Everything happens in throwaway repos under a temp dir, with a local bare repo as "origin".
# Fake data only (assembled at run time); nothing is ever pushed anywhere but that bare repo.
#   bash tools/phone-config/tests/test-leak.sh
. "$(dirname "$0")/common.sh"
. "$HOOKS/hooklib.sh"
export GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@example.invalid GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@example.invalid
export GIT_CONFIG_NOSYSTEM=1 HOME="$SCRATCH/home"; mkdir -p "$HOME"
git config --global init.defaultBranch main
git config --global core.autocrlf false

# A repo shaped like App-Block's tooling: the scanner, git hooks and Claude hooks; origin = bare.
mkrepo() {   # mkrepo <dir>
  local d="$1"
  git init -q --bare "$d.origin.git"
  git init -q "$d"
  mkdir -p "$d/tools/phone-config/tests" "$d/.claude/hooks" "$d/app/src/test/java/com/appblock/engine"
  cp "$REPO"/tools/phone-config/*.sh "$REPO/tools/phone-config/README.md" "$d/tools/phone-config/"
  cp "$REPO"/tools/phone-config/tests/*.sh "$d/tools/phone-config/tests/"
  cp -r "$REPO/.githooks" "$d/"
  cp "$REPO"/.claude/hooks/*.sh "$d/.claude/hooks/"
  echo "hello" > "$d/README.md"
  git -C "$d" add -A && git -C "$d" commit -q -m init
  git -C "$d" remote add origin "$d.origin.git"
  git -C "$d" push -q origin main
  git -C "$d" config core.hooksPath .githooks
}
LS() { (cd "$1" && shift && bash tools/phone-config/leak-scan.sh "$@" 2>&1 >/dev/null); }
refused() { (cd "$1" && shift && bash tools/phone-config/leak-scan.sh "$@" >/dev/null 2>&1); [ $? -eq 1 ]; }
clean()   { (cd "$1" && shift && bash tools/phone-config/leak-scan.sh "$@" >/dev/null 2>&1); }
WIN="07:13-08:47"   # a recognisable fake window: reports must never echo it
shape_line() { printf '%s %s allowed %s %s\n' "$TG" fake_app TUE "$WIN"; }

R="$SCRATCH/r"; mkrepo "$R"
check "clean repo: staged, tree, unpushed all pass" 'clean "$R" staged && clean "$R" tree && clean "$R" unpushed'

# ---------------------------------------------------------------- content signatures
for v in "$MK" "$(printf '%s' "$MK" | tr 'A-Z' 'a-z')" "AppBlock_Phone""_Config_Snapshot" "appblock phone"" config snapshot" "APPBLOCKPHONE""CONFIGSNAPSHOT"; do
  printf 'notes\n%s v1\n' "$v" > "$R/n.md"; git -C "$R" add n.md
  check "marker variant refused: $v" 'refused "$R" staged'
  git -C "$R" rm -q --cached n.md; rm -f "$R/n.md"
done
shape_line > "$R/s.md"; git -C "$R" add s.md
check "snapshot-shaped line (no marker) refused" 'refused "$R" staged'
out="$(LS "$R" staged)"; check "report never prints the content" '! printf "%s" "$out" | grep -q "$WIN"' "$out"
git -C "$R" rm -q --cached s.md; rm -f "$R/s.md"
for l in "stored"".version=6" "exceptionWindow""Minutes=60" "build"".rulesVersion=6" "$(printf 'blob=%s%s|6|60|x' dura ble1)" "$(printf 'x %s%s|6|60|tiktok' dura ble1)" "$(printf '%s %s caps weekday=5' "$TG" x)" "$(printf '%s %s enabled=1 mode=daily-budget' "$TG" x)"; do
  printf '%s\n' "$l" > "$R/s.txt"; git -C "$R" add s.txt
  check "shape refused: $(printf '%s' "$l" | cut -c1-30)" 'refused "$R" staged'
  git -C "$R" rm -q --cached s.txt; rm -f "$R/s.txt"
done
{ printf '%s v1\n' "$MK"; shape_line; } | iconv -f UTF-8 -t UTF-16LE > "$R/u16.bin" 2>/dev/null || { { printf '%s v1\n' "$MK"; shape_line; } | sed 's/./&\x00/g' > "$R/u16.bin"; }
git -C "$R" add u16.bin
check "UTF-16 copy refused" 'refused "$R" staged'
git -C "$R" rm -q --cached u16.bin; rm -f "$R/u16.bin"
shape_line | gzip -c > "$R/data.dat"; git -C "$R" add data.dat
check "gzip copy (no .gz name) refused" 'refused "$R" staged'
git -C "$R" rm -q --cached data.dat; rm -f "$R/data.dat"
PY="$(command -v python3 || command -v python)"
if [ -n "$PY" ] && command -v unzip >/dev/null; then
  shape_line > "$SCRATCH/inner.txt"; (cd "$SCRATCH" && "$PY" -I -m zipfile -c "$R/a.zip" inner.txt)
  git -C "$R" add a.zip; check "zip copy refused" 'refused "$R" staged'
  git -C "$R" rm -q --cached a.zip; rm -f "$R/a.zip"
fi
mkdir -p "$R/app/src/test/java/com/appblock/engine"
shape_line > "$R/app/src/test/java/com/appblock/engine/ConfigSnapshotTest.kt"; git -C "$R" add app
check "format-defining test file: shapes allowed" 'clean "$R" staged'
printf '%s v1\n' "$MK" >> "$R/app/src/test/java/com/appblock/engine/ConfigSnapshotTest.kt"; git -C "$R" add app
check "format-defining test file: marker still refused" 'refused "$R" staged'
git -C "$R" rm -q -r --cached app; rm -rf "$R/app"

# ---------------------------------------------------------------- paths
for p in tools/phone-config/latest.txt tools/phone-config/2026-12-01_1200.txt Phone_Config/x.md docs/PHONECONFIG.md notes/snapshot-2.txt x/latest.txt PHONE-CONFIG/a.json; do
  mkdir -p "$R/$(dirname "$p")"; echo hi > "$R/$p"; git -C "$R" add -f "$p"
  check "path refused: $p" 'refused "$R" staged'
  git -C "$R" rm -q --cached "$p"; rm -f "$R/$p"
done
check "the tooling's own files are allowed" 'clean "$R" tree'

# ---------------------------------------------------------------- messages, tags, ranges
shape_line > "$SCRATCH/msg"; check "commit-msg: shaped message refused" 'refused "$R" msgfile "$SCRATCH/msg"'
echo "fix the hours check" > "$SCRATCH/msg"; check "commit-msg: plain message passes" 'clean "$R" msgfile "$SCRATCH/msg"'
echo x >> "$R/README.md"; git -C "$R" commit -q --no-verify -am "$(printf 'harmless\n\n'; shape_line)"
check "range: commit MESSAGE with a snapshot line refused" 'refused "$R" range origin/main..HEAD'
check "unpushed: same" 'refused "$R" unpushed'
git -C "$R" reset -q --hard origin/main
check "after reset: unpushed clean again" 'clean "$R" unpushed'
git -C "$R" tag -a v-test -m "$(printf 'release\n%s v1\n' "$MK")"
check "unpushed: annotated tag message refused" 'refused "$R" unpushed'
check "pre-push: pushing the tag refused" 'printf "refs/tags/v-test %s refs/tags/v-test %s\n" "$(git -C "$R" rev-parse v-test)" 0000000000000000000000000000000000000000 | (cd "$R" && bash tools/phone-config/leak-scan.sh push origin >/dev/null 2>&1); [ $? -eq 1 ]'
git -C "$R" tag -d v-test >/dev/null
git -C "$R" checkout -q -b side; shape_line > "$R/x.md"; git -C "$R" add x.md; git -C "$R" commit -q --no-verify -m side; git -C "$R" checkout -q main
check "unpushed: leak on a branch that is not checked out refused" 'refused "$R" unpushed'
git -C "$R" branch -q -D side
shape_line > "$R/README.md"; git -C "$R" stash -q
check "unpushed: leak in a stash refused" 'refused "$R" unpushed'
git -C "$R" stash drop -q
git -C "$R" checkout -q -b added; shape_line > "$R/y.md"; git -C "$R" add y.md; git -C "$R" commit -q --no-verify -m a; echo ok > "$R/y.md"; git -C "$R" commit -q --no-verify -am b
check "range: added then deleted in a later commit still refused" 'refused "$R" range origin/main..added'
before="$(git -C "$R" rev-parse origin/main)"
check "ci: before..sha refused" 'refused "$R" ci "$before" added'
check "ci: new branch (zero before) refused" 'refused "$R" ci 0000000000000000000000000000000000000000 added'
check "ci: clean range passes" 'clean "$R" ci "$before" "$before"'
git -C "$R" checkout -q main; git -C "$R" branch -q -D added
check "unpushed cache: clean answer cached in the git dir" 'clean "$R" unpushed && [ -f "$R/.git/appblock-leak-scan.clean" ]'

# ---------------------------------------------------------------- the git hooks themselves
shape_line > "$R/leak.md"; git -C "$R" add leak.md
check "githooks: pre-commit refuses" '! git -C "$R" commit -q -m x 2>/dev/null'
git -C "$R" commit -q --no-verify -m x
check "githooks: pre-push refuses a commit made with --no-verify" '! git -C "$R" push -q origin main 2>/dev/null && [ "$(git -C "$R" rev-parse origin/main)" = "$before" ]'
echo x > "$R/ok.md"; git -C "$R" add ok.md
check "githooks: commit-msg refuses a shaped message" '! git -C "$R" commit -q -m "$(shape_line)" 2>/dev/null'
git -C "$R" reset -q --hard origin/main

# ---------------------------------------------------------------- Claude hook
SP="$SCRATCH/with space/r2"; mkdir -p "$SCRATCH/with space"; mkrepo "$SP"
H() { payload "$1" "${2:-$SCRATCH}" | APPBLOCK_KNOWN_REPOS="${3:-$R}" bash "$HOOKS/guard-phone-config-leak.sh"; }
dec() { sed -n 's/.*"permissionDecision":"\([a-z]*\)".*/\1/p'; }
denied() { [ "$(printf '%s' "$1" | dec)" = deny ]; }
check "hook: clean repo, git push allowed" '[ -z "$(H "git push" "$R")" ]'
check "hook: clean repo, gh pr view allowed" '[ -z "$(H "gh pr view 1" "$R")" ]'
check "hook: unrelated command ignored" '[ -z "$(H "ls -la" "$R")" ]'
# bypasses
for c in "git commit --no-verify -m x" "git commit -nm x" "git commit -a -n -m x" "git -c core.hooksPath=/dev/null push" "git -c core.hookspath= commit -m x" \
         "GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=core.hooksPath GIT_CONFIG_VALUE_0=x git push" "git --config-env=core.hooksPath=X push" "git send-pack origin main" "git push --no-verify"; do
  check "hook: bypass denied: $c" 'denied "$(H "$c" "$R")"'
done
check "hook: setting hooksPath to .githooks allowed" '[ -z "$(H "git config core.hooksPath .githooks" "$R")" ]'
# reads of hooksPath are not overrides
for c in "git config --get core.hooksPath" "git config core.hooksPath" "git config --get-all core.hooksPath" \
         "git config --local --get core.hooksPath" "git config --show-origin --get core.hooksPath" \
         "git config --list" "git config --list --show-origin" "git config get core.hooksPath" \
         "git -C \"$SP\" config --get core.hooksPath" "git config --local core.hooksPath .githooks" \
         "git config --list --show-origin | grep -i hookspath" "echo \$(git config --get core.hooksPath)"; do
  check "hook: hooksPath read/allowed: $c" '[ -z "$(H "$c" "$R")" ]'
done
# ... while real overrides still are
for c in "git config core.hooksPath /dev/null" "git config core.hooksPath .git/hooks" "git config --unset core.hooksPath" \
         "git config --unset-all core.hooksPath" "git config --replace-all core.hooksPath x" "git config --add core.hooksPath x" \
         "git config --global core.hooksPath .githooks" "git config --file .git/config core.hooksPath x" \
         "git config set core.hooksPath x" "git config unset core.hooksPath" "git config --get core.hooksPath && git config core.hooksPath x" \
         "git -c core.hooksPath=x config --get core.hooksPath" "git config --get core.hooksPath; git -c core.hooksPath=/dev/null push" \
         "echo hooksPath=x >> .git/config && git status" "GIT_CONFIG_PARAMETERS=x git config --get core.hooksPath"; do
  check "hook: hooksPath override still denied: $c" 'denied "$(H "$c" "$R")"'
done
# command text, files, paths
check "hook: snapshot line in the command text denied" 'denied "$(H "gh pr comment 1 --body \"$(shape_line)\"" "$R")"'
shape_line > "$SCRATCH/body.md"; echo "plain" > "$SCRATCH/ok.md"
check "hook: gh pr create --body-file <leaky file> denied" 'denied "$(H "gh pr create --title t --body-file body.md" "$SCRATCH")"'
check "hook: gh pr create --body-file <clean file> allowed" '[ -z "$(H "gh pr create --title t --body-file ok.md" "$SCRATCH")" ]'
check "hook: gh gist create <leaky file> denied" 'denied "$(H "gh gist create body.md" "$SCRATCH")"'
check "hook: curl -d @<leaky file> denied" 'denied "$(H "curl -d @body.md https://example.invalid" "$SCRATCH")"'
check "hook: gh gist create phone-config/latest.txt denied by path" 'denied "$(H "gh gist create phone-config/latest.txt" "$SCRATCH")"'
mkdir -p "$SCRATCH/phone-config-check-x"; echo plain > "$SCRATCH/phone-config-check-x/ok.md"
check "hook: a checkout folder named phone-config-check-* is not a phone-config path" \
  '[ -z "$(H "gh pr create --body-file \"$SCRATCH/phone-config-check-x/ok.md\"" "$SCRATCH")" ] && [ -z "$(H "git -C \"$SCRATCH/phone-config-check-x\" status" "$SCRATCH")" ]'
check "hook: naming the tooling folder tools/phone-config is fine" '[ -z "$(H "git ls-files -s tools/phone-config .githooks" "$R")" ]'
check "hook: a snapshot-like name inside tools/phone-config is still denied" 'denied "$(H "gh gist create tools/phone-config/latest.txt" "$R")"'
# add / commit scans
shape_line > "$R/new.md"
check "hook: git add -A with an untracked leak denied" 'denied "$(H "git add -A" "$R")"'
rm -f "$R/new.md"
# an unpushed leak anywhere reachable -> deny-by-default
shape_line > "$SP/leak.md"; git -C "$SP" add leak.md; git -C "$SP" commit -q --no-verify -m leak
for c in "git push" "\"git\" push" "& 'git' push origin main" "git.exe push" "echo a
git push" "git \\
 push" "git status && git push origin HEAD:refs/heads/x" "GIT_DIR=.git git push" "gh api repos/o/r/git/blobs -f content=x" "gh pr view 1" "curl https://example.invalid" "git fetch"; do
  check "hook: unpushed leak, denied: $(printf '%s' "$c" | tr '\n' ' ')" 'denied "$(H "$c" "$SP" "$SP")"'
done
check "hook: repo reached only via -C \"path with space\" (cwd elsewhere) denied" 'denied "$(H "git -C \"$SP\" push" "$SCRATCH" "$R")"'
check "hook: repo reached only via cd \"path with space\" denied" 'denied "$(H "cd \"$SCRATCH/with space\" && cd r2 && git push" "$SCRATCH" "$R")"'
check "hook: repo reached only via --git-dir denied" 'denied "$(H "git --git-dir=\"$SP/.git\" push" "$SCRATCH" "$R")"'
for c in "git status" "git log --oneline -3" "git reset --hard origin/main" "git rebase -i HEAD~2" "git branch -D x" "git -C \"$SP\" show HEAD"; do
  check "hook: unpushed leak, local cleanup still allowed: $c" '[ -z "$(H "$c" "$SP" "$SP")" ]'
done
check "hook: rebase --exec is not treated as local cleanup" 'denied "$(H "git rebase --exec \"git push\" HEAD~1" "$SP" "$SP")"'
git -C "$SP" worktree add -q "$SCRATCH/wt" -b wtb origin/main 2>/dev/null; git -C "$SP" reset -q --hard origin/main
shape_line > "$SCRATCH/wt/w.md"; git -C "$SCRATCH/wt" add w.md; git -C "$SCRATCH/wt" commit -q --no-verify -m w
check "hook: leak committed in another worktree is seen from the main checkout" 'denied "$(H "git push" "$SP" "$SP")"'
out="$(H "git push" "$SP" "$SP")"; check "hook: the deny reason never echoes the content" '! printf "%s" "$out" | grep -q "$WIN"' "$out"
check "hook: overall watchdog denies when the scan overruns" 'denied "$(payload "git push" "$SP" | APPBLOCK_KNOWN_REPOS="$SP" APPBLOCK_LEAK_TIMEOUT=0.01 bash "$HOOKS/guard-phone-config-leak.sh")"'

# ---------------------------------------------------------------- bootstrap
B="$SCRATCH/fresh"; git clone -q "$R" "$B"; git -C "$B" config --unset core.hooksPath 2>/dev/null
check "fresh clone: no hooksPath" '[ -z "$(git -C "$B" config --get core.hooksPath)" ]'
out="$(APPBLOCK_KNOWN_REPOS="$B" bash "$HOOKS/bootstrap-githooks.sh")"
check "SessionStart bootstrap sets hooksPath, says so" '[ "$(git -C "$B" config --get core.hooksPath)" = .githooks ] && printf "%s" "$out" | grep -q SET' "$out"
out="$(APPBLOCK_KNOWN_REPOS="$B" bash "$HOOKS/bootstrap-githooks.sh")"
check "SessionStart bootstrap is quiet when already set" '[ -z "$out" ]' "$out"
# main checkout on a branch WITHOUT .githooks, listed first; its worktree (same shared config) has it
M="$SCRATCH/mainold"; git clone -q "$R" "$M"; git -C "$M" config --unset core.hooksPath 2>/dev/null
git -C "$M" checkout -q -b old; git -C "$M" rm -q -r .githooks; git -C "$M" commit -q --no-verify -m "no githooks"
git -C "$M" worktree add -q "$SCRATCH/mainold-wt" -b newer origin/main 2>/dev/null
check "bootstrap setup: main has no .githooks, worktree does, hooksPath unset" \
  '[ ! -e "$M/.githooks" ] && [ -f "$SCRATCH/mainold-wt/.githooks/pre-push" ] && [ -z "$(git -C "$M" config --get core.hooksPath)" ]'
out="$(APPBLOCK_KNOWN_REPOS="$M;$SCRATCH/mainold-wt" bash "$HOOKS/bootstrap-githooks.sh")"
check "bootstrap: main without .githooks visited first still sets the shared hooksPath via its worktree" \
  '[ "$(git -C "$M" config --get core.hooksPath)" = .githooks ] && [ "$(git -C "$SCRATCH/mainold-wt" config --get core.hooksPath)" = .githooks ] && printf "%s" "$out" | grep -q SET' "$out"
N="$SCRATCH/nohooks"; git init -q "$N"; echo x > "$N/a"; git -C "$N" add a; git -C "$N" commit -q --no-verify -m a
out="$(APPBLOCK_KNOWN_REPOS="$N" bash "$HOOKS/bootstrap-githooks.sh")"
check "bootstrap: a clone with no .githooks in any worktree is left alone" '[ -z "$(git -C "$N" config --get core.hooksPath)" ] && [ -z "$out" ]' "$out"

finish
