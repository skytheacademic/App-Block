#!/usr/bin/env bash
# Runs every tools/phone-config shell test (fake adb / aapt / prediction, throwaway git repos).
# Used by CI and by hand:  bash tools/phone-config/tests/run-all.sh
here="$(cd "$(dirname "$0")" && pwd)"
rc=0
for t in test-install.sh test-leak.sh; do
  bash "$here/$t" | grep -v '^ok ' || true
  [ "${PIPESTATUS[0]}" -eq 0 ] || rc=1
done
exit $rc
