#!/bin/sh
# hurl with the suite's variables:  lib/hurl.sh <file.hurl> [hurl args...]
set -eu
file="$1"; shift
exec hurl --test --variables-file "$E2E_ROOT/.hurl-vars" --file-root . "$@" "$E2E_ROOT/hurl/$file"
