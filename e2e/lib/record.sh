#!/bin/sh
# Runs one Hurl request file and records its last response for a later Then step:
#   lib/record.sh <name> <file.hurl> [hurl args...]  ->  .state/<name>.json = {"status": N, "body": ...}
# The .hurl file must capture `body: body`. Runs in the case folder (Chainsaw's working dir).
# Exits with Hurl's status, so a failed assert/poll in the .hurl file fails the step.
set -eu
name="$1"; file="$2"; shift 2
mkdir -p .state
rc=0
hurl --json --variables-file "$E2E_ROOT/.hurl-vars" --file-root . "$@" "$E2E_ROOT/hurl/$file" \
  > ".state/$name.report.json" || rc=$?
jq '.entries[-1] | {
      status: .calls[-1].response.status,
      body: ((.captures[]? | select(.name == "body") | .value | (try fromjson catch .)) // null)
    }' ".state/$name.report.json" > ".state/$name.json"
cat ".state/$name.json"
exit "$rc"
