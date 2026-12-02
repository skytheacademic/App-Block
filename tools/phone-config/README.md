# tools/phone-config — read the phone's rules, predict an install

The owner's rule: **never assume the phone's block settings** — they are edited on-device and drift
from `DefaultRules`. These tools read them and say what an install would change. Nothing here writes
to the phone; nothing here writes phone data into a git work tree.

## Read (snapshot)
```
bash tools/phone-config/snapshot.sh            # → <Dropbox>/phone-config/<date>_<time>-<pid>-<n>.txt + latest.txt
bash tools/phone-config/snapshot.sh --print    # print only, write nothing
```
- Under the hood: `adb shell dumpsys activity service com.appblock/.service.AppBlockerAccessibilityService config`
  - `Service.dump()` runs in the app's own process, so it works on the **non-debuggable release
    build** (`run-as` is refused there). `dumpsys accessibility` never calls into the service.
  - Without the `config` argument the dump prints one hint line, so bug reports never carry the blocklist.
  - Read-only: it peeks the stored blob; it does not seed, migrate or save.
- Needs App-Block **0.15.0+** with its accessibility service running, and one adb device
  (`ANDROID_SERIAL` to pick when several are attached).
- Exactly one snapshot per dump (one marker, one `blob=` line, last) — anything else is refused.
- Dropbox folder: `$APPBLOCK_DROPBOX`, else the known laptop/desktop paths (`lib.sh`). Refuses to
  write inside any git work tree — **fail closed**: a `.git` in any parent, git missing, or any git
  error other than "not a git repository" all count as "inside a repo".
- File names carry time, pid and a counter (created with noclobber), so two readings never overwrite.
- Exit codes: `0` ok · `2` phone unreachable · `3` marker missing (old build / service off) ·
  `4` no safe place to write · `5` usage.
- Format (`engine/ConfigSnapshot.kt`): marker line, versions, stored rules version, exception window,
  each target sorted (switch, mode, caps, allowed hours Mon→Sun), sorted domains, last line `blob=`
  (`EngineCodec.encodeDurable`). Usage, exception state, key hash and unlock state are left out.
  Two readings of the same config are byte-identical, so `diff` = drift.

## Predict an install
```
./gradlew :app:predictInstall -Psnapshot="<Dropbox>/phone-config/latest.txt"
```
- Replays the first launch after updating to a **release** build of this checkout: same stored
  version → nothing; different → `DurableSettings.migrate` (additive or full re-seed); unreadable →
  replaced by the seed. Then `DurableChangeGate.changes`, printed before → after, `[TIGHTEN]`/`[LOOSEN]`/`[NEUTRAL]`.
- Ends with positive machine lines: `rules.identical=yes|no`, `seed.mayAdd=<n>`, `verdict=`,
  `predicted.blob=` (what the phone should store afterwards).
- It predicts **this checkout's source**. An APK is only checked against it by versionCode (see below).
- The report goes to the system temp dir and is deleted after printing — never into `app/build`.

## Install hooks (`.claude/hooks/`, mirrored in the Dropbox project's `.claude/`)
- `guard-apk-install.sh` (PreToolUse) on anything that looks like an install → `install-check.sh pre`:
  fresh snapshot (logged), drift vs `latest.txt`, install targets, prediction.
  - Output order: `VERDICT:` line, per-target counts, every `NOT CHECKED:` reason, `full report:`
    path (in Dropbox `phone-config/install-check-*.txt`), ≤ 40 detail lines, `TRUNCATED, N more lines`,
    and last `RESULT=NO_CHANGE | CHANGE | NOT_CHECKED`.
  - **Prompts only on changes (owner, 2026-12-02):** `RESULT=NO_CHANGE` as the only RESULT line and
    last line, no `NOT CHECKED`/`TRUNCATED` anywhere → the hook prints nothing (normal permissions;
    never "allow"). Everything else → **ask**, with the summary. `NO_CHANGE` is printed only when every
    step succeeded: phone read, an earlier reading exists and nothing drifted, every target identified,
    APK versionCode = source, prediction `rules.identical=yes` + `seed.mayAdd=0` + `verdict=NO CHANGE`
    (or every target is another package).
  - Targets: gradle `installRelease` (this checkout) / `installDebug` / `installDebugFast` (other
    packages) by exact task name; abbreviations (`iR`) → NOT CHECKED. `adb install*` APKs are read with
    the SDK's `aapt dump badging`: package ≠ `com.appblock` → other package; `com.appblock` with a
    versionCode ≠ source → NOT CHECKED. `pm install*` (phone-side APK) → NOT CHECKED.
  - Detection unescapes JSON (`\n`, `\t`, `\uXXXX`), joins line continuations (`\`, backtick, `^`),
    drops quotes/backticks, and catches `pm install-create/-commit`, `Start-Process adb -ArgumentList
    'install'`, `.\gradlew.bat :app:iR`. **Not caught:** an install hidden in a variable, alias,
    function or wrapper script (`$a install`, `bash deploy.sh`).
  - Bounded: the check is killed after 270 s (hook limit 300 s) and that asks.
- `post-install-check.sh` (PostToolUse): re-reads the phone (polls for the update's migration) within
  an 80 s hard limit and reports whether the stored rules match `predicted.blob` (labelled when
  seed.txt additions explain a mismatch). Ignores heredoc bodies written with `cat`/`tee`.
- Tests: `bash tools/phone-config/tests/run-all.sh` (fake adb on PATH, fake aapt, fake prediction,
  scratch Dropbox; also run in CI).

## Leak guards — best effort, not a proof
`leak-scan.sh staged|worktree|tree|unpushed|push|range|ci|msgfile|files|text` — the single scanner
behind `.githooks/` (pre-commit, commit-msg, pre-push), CI and the Claude hook.
- Recognises: the marker in any case/separator; snapshot-shaped lines (`target <key> allowed MON …`,
  `… enabled=1 mode=`, `… caps weekday=`, `stored.version=`, `exceptionWindowMinutes=`,
  `build.rulesVersion=`, the `blob=` line, the codec's blob shape) outside the few files that define
  that format; forbidden paths (`phone-config`/`phone_config`/`phoneconfig` anywhere, any case, except
  this folder's listed tool files; `snapshot*.txt`, `latest.txt`, `install-check-*.txt`,
  `.pending-install`); inside UTF-16, gzip and zip/jar; commit messages and annotated tags.
- **Misses:** re-encoded data (base64, encryption, a hand-written paraphrase), and anything pushed
  from a clone without the hooks via `--no-verify`. The only real backstop is server-side GitHub push
  protection with a custom pattern (setup steps in the top-level README).
- Reports name files, commits and signatures only — never the matched content (CI logs are public).
- Claude hook `guard-phone-config-leak.sh` is deny-by-default: any git/gh/curl/network command is
  denied while any reachable App-Block repo (and its worktrees) has an unpushed leak, except pure
  local git cleanup; `--no-verify`, `commit -n`, `core.hooksPath` overrides, `GIT_CONFIG_*` and
  `send-pack` are always denied; files a `gh`/`curl` command names are scanned.
- Bootstrap: every Gradle build fails until `git config core.hooksPath .githooks` (skipped on CI);
  the SessionStart hook `bootstrap-githooks.sh` sets it on the known clones automatically.
