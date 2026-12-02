#!/usr/bin/env bash
# SessionStart: make sure every reachable App-Block clone runs the repo's leak hooks
# (git config core.hooksPath .githooks). A fresh clone has no hooks at all until this is set; the
# Gradle build also refuses to run without it (app/build.gradle.kts, checkGitHooks).
# The setting lives in the clone's shared config (its git common dir), so it is decided once per
# common dir, looking at ALL its worktrees: it is set when ANY of them has .githooks/pre-push (the
# main checkout may sit on an older branch without the folder; for such a checkout the setting is
# harmless - git just finds no hooks there). Prints a loud line when it changes one.
# The same file lives in the Dropbox project's .claude/hooks/ and the code repo's .claude/hooks/.

. "$(dirname "$0")/hooklib.sh" 2>/dev/null || exit 0
seen=" "
while IFS= read -r d; do
  [ -n "$d" ] && [ -d "$d" ] || continue
  t="$(git -C "$d" rev-parse --show-toplevel 2>/dev/null)" || continue
  c="$(git -C "$t" rev-parse --path-format=absolute --git-common-dir 2>/dev/null)" || continue
  case "$seen" in *" $c "*) continue ;; esac
  has=0
  while IFS= read -r w; do
    [ -n "$w" ] && [ -f "$w/.githooks/pre-push" ] && { has=1; break; }
  done < <(printf '%s\n' "$t"; git -C "$t" worktree list --porcelain 2>/dev/null | sed -n 's/^worktree //p')
  seen="$seen$c "   # decided for this common dir (all its worktrees were considered)
  [ $has = 1 ] || continue
  cur="$(git -C "$t" config --get core.hooksPath 2>/dev/null)"
  [ "$cur" = ".githooks" ] && continue
  if git -C "$t" config core.hooksPath .githooks; then
    echo "App-Block: SET core.hooksPath=.githooks in $t (was '${cur:-unset}'): the phone-config leak hooks now run on commit/push."
  else
    echo "App-Block: WARNING - could not set core.hooksPath in $t; run: git -C \"$t\" config core.hooksPath .githooks"
  fi
done < <(known_repos)
exit 0
