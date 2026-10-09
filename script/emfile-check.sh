#!/usr/bin/env bash
# H.14 gate: run script/emfile_check.clj with a low file-descriptor limit, so
# the server's accept fails with EMFILE once idle connections use up the fds.
# Run from the repo root. JOLT overrides the launcher (default: jolt on PATH).
set -u
JOLT="${JOLT:-jolt}"
ulimit -n "${EMFILE_LIMIT:-64}"
JOLT_PWD="$PWD" JOLT_QUIET=1 "$JOLT" run "$PWD/script/emfile_check.clj"
