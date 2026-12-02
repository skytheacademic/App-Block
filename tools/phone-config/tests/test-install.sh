#!/usr/bin/env bash
# Tests for the install guard (.claude/hooks/guard-apk-install.sh), post-install hook and
# tools/phone-config/install-check.sh. Fake adb, fake aapt, fake prediction, scratch Dropbox.
#   bash tools/phone-config/tests/test-install.sh
. "$(dirname "$0")/common.sh"
. "$HOOKS/hooklib.sh"
setup_fake_adb
setup_dropbox
PC="$APPBLOCK_DROPBOX/phone-config"

# ---------------------------------------------------------------- 1. detection
A="a""db"; I="in""stall"; G="./gra""dlew"   # assembled so the agent's own shell commands never look like installs
yes_cases=(
  "$A $I app/build/outputs/apk/release/app-release.apk"
  "$A -s FAKE0001 $I -r x.apk"
  "$A \\
  $I x.apk"
  "$A \`
 $I x.apk"
  "$A^
 $I x.apk"
  "\"$A\" \"$I\" x.apk"
  "'$A' '$I' x.apk"
  "& '$A' $I x.apk"
  "C:\\Android\\platform-tools\\$A.exe $I x.apk"
  "Start-Process $A -ArgumentList '$I','x.apk' -Wait"
  "Start-Process -FilePath $A.exe -ArgumentList @('$I', 'x.apk')"
  "$A $I-multiple a.apk b.apk"
  "$A shell pm $I-create"
  "$A shell 'pm $I-commit 1234'"
  "$A shell cmd package $I -r /data/local/tmp/x.apk"
  "$G ${I}Release"
  "$G :app:iR"
  "$G app:insRel"
  "$G -q iDF"
  "cd x && .\\gra""dlew.bat :app:${I}Release"
  "echo hi; $G ${I}Debug ${I}Release"
)
no_cases=(
  "git status"
  "$G assembleRelease"
  "$G test lint"
  "echo $I"
  "$A devices"
  "$A un$I com.example"
  "$G :app:predictInstall"
)
for c in "${yes_cases[@]}"; do check "detects: $(printf '%s' "$c" | tr '\n' ' ')" 'is_install "$c"'; done
for c in "${no_cases[@]}"; do check "ignores: $c" '! is_install "$c"'; done
# A literal tab between the words, and \n escapes, straight from JSON:
tabpl='{"tool_input":{"command":"'"$A"'\t'"$I"' x.apk"}}'
check "detects: JSON \\t between words" 'is_install "$(printf "%s" "$tabpl" | json_get command)"'
nlpl='{"tool_input":{"command":"echo ok\n'"$A"' \\\n '"$I"' x.apk"}}'
check "detects: JSON \\n + continuation" 'is_install "$(printf "%s" "$nlpl" | json_get command)"'
check "json_get ignores a key name inside a string" '[ "$(printf "%s" "{\"a\":\"\\\"command\\\": \\\"no\\\"\",\"command\":\"yes\"}" | json_get command)" = yes ]'
check "cmdparse block identical in hooklib.sh and lib.sh" \
  'diff <(awk "/^# >>> cmdparse/{on=1} on{print} /^# <<< cmdparse/{on=0}" "$HOOKS/hooklib.sh") <(awk "/^# >>> cmdparse/{on=1} on{print} /^# <<< cmdparse/{on=0}" "$REPO/tools/phone-config/lib.sh") >/dev/null && grep -q ">>> cmdparse" "$HOOKS/hooklib.sh"'
je_want='abc d\"\\\n'; je_got="$(printf 'a\001b\033c\td\r"\\' | json_escape)"
check "json_escape strips control chars, escapes quote and backslash" '[ "$je_got" = "$je_want" ]' "$je_got"
post_heredoc="cat > s.sh <<'EOF'
$A $I x.apk
EOF
echo done"
check "post hook: heredoc body written by cat is not an install" '! is_install "$(printf "%s\n" "$post_heredoc" | strip_file_heredocs)"'
run_heredoc="bash <<'EOF'
$A $I x.apk
EOF"
check "post hook: heredoc fed to bash still counts" 'is_install "$(printf "%s\n" "$run_heredoc" | strip_file_heredocs)"'

# ---------------------------------------------------------------- 2. guard decision table (canned check output)
FAKEREPO="$SCRATCH/fakerepo"; mkdir -p "$FAKEREPO/tools/phone-config"
cat > "$FAKEREPO/tools/phone-config/install-check.sh" <<'EOF'
#!/usr/bin/env bash
[ -n "${FAKE_SLEEP:-}" ] && sleep "$FAKE_SLEEP"
cat "$FAKE_CHECK_OUT"; exit "${FAKE_CHECK_RC:-0}"
EOF
export FAKE_CHECK_OUT="$SCRATCH/check.out"
guard() { APPBLOCK_KNOWN_REPOS="$FAKEREPO" bash "$HOOKS/guard-apk-install.sh"; }
decision() { sed -n 's/.*"permissionDecision":"\([a-z]*\)".*/\1/p'; }
P="$(payload "$A $I x.apk")"

printf 'VERDICT: NO CHANGE\nRESULT=NO_CHANGE\n' > "$FAKE_CHECK_OUT"
out="$(printf '%s' "$P" | guard)"; check "table: RESULT=NO_CHANGE -> no output at all" '[ -z "$out" ]' "$out"
printf 'VERDICT: CHANGE\nRESULT=CHANGE\n' > "$FAKE_CHECK_OUT"
out="$(printf '%s' "$P" | guard)"; check "table: CHANGE -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"
printf 'NOT CHECKED: phone unreachable\nRESULT=NOT_CHECKED\n' > "$FAKE_CHECK_OUT"
out="$(printf '%s' "$P" | guard)"; check "table: NOT_CHECKED -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"
printf 'x\nTRUNCATED, 9 more lines\nRESULT=NO_CHANGE\n' > "$FAKE_CHECK_OUT"
out="$(printf '%s' "$P" | guard)"; check "table: TRUNCATED + NO_CHANGE -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"
printf 'NOT CHECKED: x\nRESULT=NO_CHANGE\n' > "$FAKE_CHECK_OUT"
out="$(printf '%s' "$P" | guard)"; check "table: NOT CHECKED text + NO_CHANGE -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"
printf 'RESULT=NO_CHANGE\nmore\n' > "$FAKE_CHECK_OUT"
out="$(printf '%s' "$P" | guard)"; check "table: RESULT not last -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"
printf 'RESULT=CHANGE\nRESULT=NO_CHANGE\n' > "$FAKE_CHECK_OUT"
out="$(printf '%s' "$P" | guard)"; check "table: two RESULT lines -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"
printf 'VERDICT: NO CHANGE\n' > "$FAKE_CHECK_OUT"
out="$(printf '%s' "$P" | guard)"; check "table: no RESULT line -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"
: > "$FAKE_CHECK_OUT"
out="$(printf '%s' "$P" | guard)"; check "table: empty output -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"
printf 'RESULT=NO_CHANGE\n' > "$FAKE_CHECK_OUT"
out="$(printf '%s' "$P" | FAKE_CHECK_RC=3 guard)"; check "table: check exits non-zero -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"
out="$(printf '%s' "$P" | FAKE_SLEEP=5 APPBLOCK_CHECK_TIMEOUT=1 guard)"; check "table: check times out -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ] && printf "%s" "$out" | grep -q "timed out"' "$out"
{ for i in $(seq 1 400); do echo "line $i of a long report"; done; echo RESULT=NO_CHANGE; } > "$FAKE_CHECK_OUT"
out="$(printf '%s' "$P" | guard)"; check "table: output over the guard's limit -> ask, says TRUNCATED" '[ "$(printf "%s" "$out" | decision)" = ask ] && printf "%s" "$out" | grep -q TRUNCATED' "$out"
out="$(printf '%s' "$P" | APPBLOCK_KNOWN_REPOS="$SCRATCH/none" bash "$HOOKS/guard-apk-install.sh")"
check "table: no checkout found -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"
out="$(payload "git status" | guard)"; check "table: not an install -> no output" '[ -z "$out" ]' "$out"
printf 'VERDICT: CHANGE\nRESULT=CHANGE\n' > "$FAKE_CHECK_OUT"
for c in "${yes_cases[@]}"; do
  out="$(payload "$c" | guard)"
  check "guard asks on: $(printf '%s' "$c" | tr '\n' ' ')" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"
done
check "guard output is valid-looking JSON (one line, no raw control chars)" \
  '[ "$(printf "%s" "$out" | wc -l)" -le 1 ] && ! printf "%s" "$out" | LC_ALL=C grep -q "[[:cntrl:]]"'

# ---------------------------------------------------------------- 3. install-check.sh with fakes
IC="$REPO/tools/phone-config/install-check.sh"
SRCVC="$(grep -E '^[[:space:]]*versionCode[[:space:]]*=' "$REPO/app/build.gradle.kts" | tr -dc '0-9')"
cat > "$FAKEBIN/aapt" <<'EOF'
#!/usr/bin/env bash
# Fake aapt: "dump badging <apk>" answers from $FAKE_AAPT_MAP lines "<basename>|<package>|<versionCode>".
[ "$1 $2" = "dump badging" ] || exit 2
l="$(grep -F "$(basename "$3")|" "$FAKE_AAPT_MAP" | head -n 1)"
[ -n "$l" ] || { echo "ERROR: dump failed" >&2; exit 1; }
IFS='|' read -r _ p v <<<"$l"
echo "package: name='$p' versionCode='$v' versionName='x' platformBuildVersionName='16'"
EOF
chmod +x "$FAKEBIN/aapt"
export APPBLOCK_AAPT="$FAKEBIN/aapt" FAKE_AAPT_MAP="$SCRATCH/aapt.map"
mkdir -p "$SCRATCH/out/debugFast-try" "$SCRATCH/out/rel"
: > "$SCRATCH/out/debugFast-try/app-release.apk"; : > "$SCRATCH/out/rel/app-release.apk"; : > "$SCRATCH/out/app-debug.apk"; : > "$SCRATCH/out/old.apk"; : > "$SCRATCH/out/broken.apk"
printf 'app-release.apk|com.appblock|%s\napp-debug.apk|com.appblock.debug|%s\nold.apk|com.appblock|1\n' "$SRCVC" "$SRCVC" > "$FAKE_AAPT_MAP"
cat > "$SCRATCH/predict" <<'EOF'
#!/usr/bin/env bash
cat "$FAKE_PRED"
EOF
export APPBLOCK_PREDICT_CMD="bash $SCRATCH/predict" FAKE_PRED="$SCRATCH/pred.txt"
pred_nochange() { printf 'source x\npath: none\nchanges: 0 (loosen 0, tighten 0)\nrules.identical=yes\nseed.mayAdd=0\nverdict=NO CHANGE\npredicted.blob=%s\n' "fakeblob" > "$FAKE_PRED"; }
pred_change() {
  { printf 'source x\npath: FULL RE-SEED\nchanges: %s (loosen %s, tighten 0)\n' "$1" "$1"
    for i in $(seq 1 "$1"); do printf '  [LOOSEN] Reels + Explore (ig_reels_explore): allowed hours widened %s\n' "$i"; done
    printf 'rules.identical=no\nseed.mayAdd=0\nverdict=LOOSENS - owner yes required\npredicted.blob=x\n'; } > "$FAKE_PRED"
}
icrun() { bash "$IC" pre "$1" "$SCRATCH/out"; }
result() { printf '%s\n' "$1" | tail -n 1; }

fake_snapshot 30 6 "00:00-06:00" > "$FAKE_PHONE"
pred_nochange
REL="$A $I -r $SCRATCH/out/rel/app-release.apk"
out="$(icrun "$REL")"; check "check: first reading (no latest.txt) -> NOT_CHECKED" '[ "$(result "$out")" = RESULT=NOT_CHECKED ]' "$out"
check "check: VERDICT is the first line" '[ "$(printf "%s\n" "$out" | head -n 1 | cut -c1-8)" = VERDICT: ]' "$out"
check "check: snapshot + latest.txt logged to the scratch Dropbox" '[ -f "$PC/latest.txt" ] && [ "$(ls "$PC" | grep -c "^20")" -ge 1 ]'
out="$(icrun "$REL")"; check "check: no drift + NO CHANGE prediction -> RESULT=NO_CHANGE" '[ "$(result "$out")" = RESULT=NO_CHANGE ] && ! printf "%s" "$out" | grep -q "NOT CHECKED"' "$out"
check "check: full report saved, path printed" 'f="$(printf "%s\n" "$out" | sed -n "s/^full report: //p")"; [ -f "$f" ] && case "$f" in "$PC"/install-check-*) true ;; *) false ;; esac' "$out"
fake_snapshot 30 6 "00:00-07:00" > "$FAKE_PHONE"
out="$(icrun "$REL")"; check "check: drift since latest.txt -> CHANGE, drift counted per target" '[ "$(result "$out")" = RESULT=CHANGE ] && printf "%s" "$out" | grep -q "per target: ig_reels_explore: 14 drift"' "$out"
out="$(icrun "$REL")"; check "check: drift settled on the next reading -> NO_CHANGE" '[ "$(result "$out")" = RESULT=NO_CHANGE ]' "$out"
pred_change 3
out="$(icrun "$REL")"; check "check: predicted loosening -> CHANGE with per-target counts up front" '[ "$(result "$out")" = RESULT=CHANGE ] && printf "%s\n" "$out" | sed -n 2p | grep -q "Reels + Explore (ig_reels_explore): 3 loosen"' "$out"
pred_change 80
out="$(icrun "$REL")"; check "check: long report -> TRUNCATED marker with count + full report path, verdict still first" \
  'printf "%s" "$out" | grep -Eq "^TRUNCATED, [0-9]+ more lines - full report: .*install-check-" && [ "$(result "$out")" = RESULT=CHANGE ] && printf "%s\n" "$out" | head -n 1 | grep -q "VERDICT: CHANGE"' "$out"
f="$(printf '%s\n' "$out" | sed -n 's/^full report: //p')"
check "check: the full report holds every loosening" '[ "$(grep -c "\[LOOSEN\]" "$f")" -eq 80 ]'
printf 'source x\nchanges: 0 (loosen 0, tighten 0)\nrules.identical=yes\nseed.mayAdd=2\nverdict=NO CHANGE\n' > "$FAKE_PRED"
out="$(icrun "$REL")"; check "check: seed.txt may add -> CHANGE, not NO_CHANGE" '[ "$(result "$out")" = RESULT=CHANGE ]' "$out"
printf 'source x\nchanges: 0\nverdict=NO CHANGE\n' > "$FAKE_PRED"
out="$(icrun "$REL")"; check "check: prediction without the positive lines -> not NO_CHANGE" '[ "$(result "$out")" != RESULT=NO_CHANGE ]' "$out"
printf 'garbage\n' > "$FAKE_PRED"
out="$(icrun "$REL")"; check "check: prediction failed -> NOT_CHECKED" '[ "$(result "$out")" = RESULT=NOT_CHECKED ]' "$out"
pred_nochange
out="$(icrun "$A $I $SCRATCH/out/old.apk")"; check "check: APK versionCode != source -> NOT_CHECKED" '[ "$(result "$out")" = RESULT=NOT_CHECKED ] && printf "%s" "$out" | grep -q "versionCode 1 but"' "$out"
out="$(icrun "$A $I $SCRATCH/out/broken.apk")"; check "check: unreadable APK -> NOT_CHECKED" '[ "$(result "$out")" = RESULT=NOT_CHECKED ]' "$out"
out="$(icrun "$A $I $SCRATCH/out/missing.apk")"; check "check: missing APK -> NOT_CHECKED" '[ "$(result "$out")" = RESULT=NOT_CHECKED ]' "$out"
out="$(icrun "$A $I \$APK")"; check "check: APK hidden in a variable -> NOT_CHECKED" '[ "$(result "$out")" = RESULT=NOT_CHECKED ]' "$out"
winpath="$(cd "$SCRATCH/out/rel" && pwd -W 2>/dev/null || pwd)"
out="$(icrun "$A $I \"$(printf '%s' "$winpath" | tr '/' '\\')\\app-release.apk\"")"
check "check: Windows backslash path is normalised" '[ "$(result "$out")" = RESULT=NO_CHANGE ]' "$out"
out="$(icrun "$A $I $SCRATCH/out/app-debug.apk")"; check "check: debug APK (by its manifest) -> NO_CHANGE, no prediction" '[ "$(result "$out")" = RESULT=NO_CHANGE ] && printf "%s" "$out" | grep -q "another package"' "$out"
printf 'garbage\n' > "$FAKE_PRED"
out="$(icrun "$A $I $SCRATCH/out/debugFast-try/app-release.apk")"
check "check: release APK in a debugFast-named folder is NOT skipped" '[ "$(result "$out")" = RESULT=NOT_CHECKED ] && printf "%s" "$out" | grep -q "prediction failed"' "$out"
out="$(icrun "$G ${I}Release ${I}Debug")"; check "check: installRelease installDebug is a release install (prediction runs)" 'printf "%s" "$out" | grep -q "prediction failed"' "$out"
out="$(icrun "$G ${I}Debug ${I}DebugFast")"; check "check: only debug/fast gradle tasks -> NO_CHANGE" '[ "$(result "$out")" = RESULT=NO_CHANGE ]' "$out"
out="$(icrun "$G :app:iR")"; check "check: abbreviated gradle task -> NOT_CHECKED" '[ "$(result "$out")" = RESULT=NOT_CHECKED ] && printf "%s" "$out" | grep -q "abbreviated"' "$out"
out="$(icrun "$A shell pm $I /data/local/tmp/x.apk")"; check "check: pm install -> NOT_CHECKED" '[ "$(result "$out")" = RESULT=NOT_CHECKED ]' "$out"
out="$(FAKE_ADB_DOWN=1 icrun "$REL")"; check "check: phone unreachable -> NOT_CHECKED" '[ "$(result "$out")" = RESULT=NOT_CHECKED ] && printf "%s" "$out" | grep -q unreachable' "$out"
{ fake_snapshot 30 6 "00:00-06:00"; fake_snapshot 30 6 "00:00-09:00"; } > "$FAKE_PHONE"
out="$(icrun "$REL")"; check "check: two snapshots in one dump -> NOT_CHECKED" '[ "$(result "$out")" = RESULT=NOT_CHECKED ]' "$out"
fake_snapshot 30 6 "00:00-06:00" > "$FAKE_PHONE"

# collisions: many saves in the same second never overwrite each other
. "$REPO/tools/phone-config/lib.sh"
for i in 1 2 3 4 5; do save_snapshot "$FAKE_PHONE" >/dev/null & done; wait
check "snapshot names never collide (5 parallel saves -> 5 files)" '[ "$(ls "$PC" | grep -c "^$(date +%Y-%m-%d)_")" -ge 5 ]'
# fail closed: a Dropbox folder inside a git tree, or git missing
mkdir -p "$SCRATCH/repo/sub"; git -C "$SCRATCH/repo" init -q
check "refuses to write inside a git work tree" '! APPBLOCK_DROPBOX="$SCRATCH/repo/sub" phone_config_dir 2>/dev/null'
check "refuses when GIT_CEILING_DIRECTORIES would hide the repo" '! GIT_CEILING_DIRECTORIES="$SCRATCH/repo" APPBLOCK_DROPBOX="$SCRATCH/repo/sub" phone_config_dir 2>/dev/null'
nogit="$SCRATCH/nogit"; mkdir -p "$nogit"; for t in bash dirname date mkdir cp env grep; do ln -s "$(command -v $t)" "$nogit/$t" 2>/dev/null || cp "$(command -v $t)" "$nogit/"; done
check "fails closed when git is missing" '! PATH="$nogit" APPBLOCK_DROPBOX="$SCRATCH/dropbox" phone_config_dir 2>/dev/null'

# ---------------------------------------------------------------- 4. end to end: guard -> real install-check (fakes) -> decision
fake_snapshot 30 6 "00:00-06:00" > "$FAKE_PHONE"
pred_nochange
bash "$IC" pre "$REL" "$SCRATCH/out" >/dev/null   # settle latest.txt
E2E() { payload "$1" "$SCRATCH/out" | APPBLOCK_KNOWN_REPOS="$REPO" bash "$HOOKS/guard-apk-install.sh"; }
out="$(E2E "$REL")"; check "e2e: nothing changes -> guard silent (normal permissions)" '[ -z "$out" ]' "$out"
fake_snapshot 30 6 "00:00-08:00" > "$FAKE_PHONE"
out="$(E2E "$REL")"; check "e2e: drift -> ask, shows was/now" '[ "$(printf "%s" "$out" | decision)" = ask ] && printf "%s" "$out" | grep -q "was: "' "$out"
pred_change 2
out="$(E2E "$REL")"; check "e2e: predicted loosening -> ask" '[ "$(printf "%s" "$out" | decision)" = ask ]' "$out"

# ---------------------------------------------------------------- 5. post hook
pred_nochange
fake_snapshot 30 6 "00:00-06:00" > "$FAKE_PHONE"
printf 'pre=%s\npredicted.blob=nomatch\nseed.mayAdd=1\n' "$PC/latest.txt" > "$PC/.pending-install"
post="$(payload "$REL" | APPBLOCK_KNOWN_REPOS="$REPO" APPBLOCK_POST_BUDGET=12 APPBLOCK_ADB_TIMEOUT=2 bash "$HOOKS/post-install-check.sh")"
check "post: seed.txt additions labelled, not a bare NO" 'printf "%s" "$post" | grep -q "does not model seed.txt"' "$post"
s=$SECONDS
printf 'pre=%s\npredicted.blob=nomatch\nseed.mayAdd=0\n' "$PC/latest.txt" > "$PC/.pending-install"
post="$(payload "$REL" | APPBLOCK_KNOWN_REPOS="$REPO" APPBLOCK_POST_BUDGET=12 APPBLOCK_ADB_TIMEOUT=2 bash "$HOOKS/post-install-check.sh")"
check "post: polling stops inside its budget" '[ $((SECONDS - s)) -le 20 ] && printf "%s" "$post" | grep -q "matches prediction: NO"' "$post"
printf 'pre=%s\npredicted.blob=nomatch\nseed.mayAdd=0\n' "$PC/latest.txt" > "$PC/.pending-install"
post="$(payload "$REL" | APPBLOCK_KNOWN_REPOS="$REPO" APPBLOCK_POST_TIMEOUT=1 APPBLOCK_POST_BUDGET=30 bash "$HOOKS/post-install-check.sh" 2>&1)"
check "post: hard timeout reported" 'printf "%s" "$post" | grep -q "timed out"' "$post"
post="$(payload "$post_heredoc" | APPBLOCK_KNOWN_REPOS="$REPO" bash "$HOOKS/post-install-check.sh")"
check "post: does not fire on a cat heredoc that mentions an install" '[ -z "$post" ]' "$post"

finish
