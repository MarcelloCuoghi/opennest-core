#!/bin/sh
# Controlla che nel repo non entrino binari proprietari, catture grezze, chiavi o file enormi.
# Uso: sh tools/repo-guard.sh            (tutti i file tracciati, usato in CI)
#      sh tools/repo-guard.sh --staged   (solo i file in stage, usato dal pre-commit)
set -eu
MAX_BYTES=${MAX_BYTES:-5242880}
if [ "${1:-}" = "--staged" ]; then
  files=$(git diff --cached --name-only --diff-filter=ACMR)
else
  files=$(git ls-files)
fi
[ -z "$files" ] && exit 0
status=0
pattern='\.(apk|apks|xapk|aab|dex|pcap|pcapng|cfa|keystore|jks|p12|pem)$|(^|/)decompiled/|(^|/)captures/raw/|btsnoop'
bad=$(printf '%s\n' "$files" | grep -Ei "$pattern" || true)
if [ -n "$bad" ]; then
  echo "x File non ammessi (binari proprietari, catture grezze o chiavi):" >&2
  printf '%s\n' "$bad" | sed 's/^/    /' >&2
  status=1
fi
big=$(printf '%s\n' "$files" | while IFS= read -r f; do
  if [ -f "$f" ] && [ "$(wc -c < "$f")" -gt "$MAX_BYTES" ]; then printf '%s\n' "$f"; fi
done || true)
if [ -n "$big" ]; then
  echo "x File oltre $MAX_BYTES byte:" >&2
  printf '%s\n' "$big" | sed 's/^/    /' >&2
  status=1
fi
exit $status
