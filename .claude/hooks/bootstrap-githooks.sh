#!/usr/bin/env bash
# SessionStart: make sure every reachable App-Block clone runs the repo's leak hooks
# (git config core.hooksPath .githooks). A fresh clone has no hooks at all until this is set; the
# Gradle build also refuses to run without it (app/build.gradle.kts, checkGitHooks).
# Only touches a clone whose checkout has .githooks/pre-push. Prints a loud line when it changes one.
# The same file lives in the Dropbox project's .claude/hooks/ and the code repo's .claude/hooks/.

. "$(dirname "$0")/hooklib.sh" 2>/dev/null || exit 0
seen=" "
while IFS= read -r d; do
  [ -n "$d" ] && [ -d "$d" ] || continue
  t="$(git -C "$d" rev-parse --show-toplevel 2>/dev/null)" || continue
  c="$(git -C "$t" rev-parse --path-format=absolute --git-common-dir 2>/dev/null)" || continue
  case "$seen" in *" $c "*) continue ;; esac
  seen="$seen$c "
  [ -f "$t/.githooks/pre-push" ] || continue
  cur="$(git -C "$t" config --get core.hooksPath 2>/dev/null)"
  [ "$cur" = ".githooks" ] && continue
  if git -C "$t" config core.hooksPath .githooks; then
    echo "App-Block: SET core.hooksPath=.githooks in $t (was '${cur:-unset}'): the phone-config leak hooks now run on commit/push."
  else
    echo "App-Block: WARNING - could not set core.hooksPath in $t; run: git -C \"$t\" config core.hooksPath .githooks"
  fi
done < <(known_repos)
exit 0
