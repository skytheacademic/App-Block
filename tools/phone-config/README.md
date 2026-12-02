# tools/phone-config — read the phone's rules, predict an install

The owner's rule: **never assume the phone's block settings** — they are edited on-device and drift
from `DefaultRules`. These tools read them and say what an install would change. Nothing here writes
to the phone; nothing here writes phone data into a git work tree.

## Read (snapshot)
```
bash tools/phone-config/snapshot.sh            # → <Dropbox>/phone-config/YYYY-MM-DD_HHMM.txt + latest.txt
bash tools/phone-config/snapshot.sh --print    # print only, write nothing
```
- Under the hood: `adb shell dumpsys activity service com.appblock/.service.AppBlockerAccessibilityService config`
  - `Service.dump()` runs in the app's own process, so it works on the **non-debuggable release
    build** (`run-as` is refused there). `dumpsys accessibility` never calls into the service.
  - Without the `config` argument the dump prints one hint line, so bug reports never carry the blocklist.
  - Read-only: it peeks the stored blob; it does not seed, migrate or save.
- Needs App-Block **0.15.0+** with its accessibility service running, and one adb device
  (`ANDROID_SERIAL` to pick when several are attached).
- Dropbox folder: `$APPBLOCK_DROPBOX`, else the known laptop/desktop paths (`lib.sh`). Refuses to
  write inside any git work tree.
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
  replaced by the seed. Then `DurableChangeGate.changes`, printed before → after, `[TIGHTEN]`/`[LOOSEN]`.
- Ends with `verdict=` and `predicted.blob=` (what the phone should store afterwards).
- debug / debugFast builds are other packages (`com.appblock.debug` / `.fast`): they never touch
  `com.appblock`'s rules.
- The report goes to the system temp dir and is deleted after printing — never into `app/build`.

## Install hooks (`.claude/hooks/`, mirrored in the Dropbox project's `.claude/`)
- `guard-apk-install.sh` (PreToolUse): on any `adb install` / `pm install` / `gradlew install*` →
  `install-check.sh pre`: fresh snapshot (logged), drift vs `latest.txt`, prediction → into the
  permission prompt. Always **ask**, never allow; any failure reads `NOT CHECKED`.
- `post-install-check.sh` (PostToolUse): re-reads the phone (polls up to 30 s for the update's
  migration) and reports whether the stored rules match `predicted.blob`.
- `guard-phone-config-leak.sh` (PreToolUse): denies `git add/commit/push` carrying a snapshot.

## Leak guards
`leak-scan.sh staged|worktree|tree|unpushed|push|range` — the single scanner behind `.githooks/`,
CI and the Claude hook. A snapshot is recognised by its marker line (never written whole in any
source file — it is assembled from parts) or by a `phone-config/` / `*.snapshot.txt` path.
