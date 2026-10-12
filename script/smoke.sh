#!/usr/bin/env bash
# HTTP smoke: start the hello server, curl it several times, check the
# responses, and confirm it did not crash. Run from the repo root.
#
#   ./script/smoke.sh
#
# JOLT overrides the launcher (default: jolt on PATH; needs jolt >= 0.8.15).
set -u
JOLT="${JOLT:-jolt}"
PORT=18090

JOLT_PWD="$PWD" JOLT_QUIET=1 "$JOLT" -m hello-server > /tmp/jolt-http.out 2>&1 &
PID=$!

# Wait for the listener (jolt cold start + bind), up to ~15s.
for _ in $(seq 1 30); do
  if nc -z 127.0.0.1 "$PORT" 2>/dev/null; then break; fi
  sleep 0.5
done

ok=1
for i in 1 2 3 4 5; do
  body=$(curl -s -m 3 "http://127.0.0.1:${PORT}/req$i")
  echo "curl $i -> $body"
  case "$body" in
    *"hello from jolt http"*"/req$i"*) ;;
    *) ok=0 ;;
  esac
done

# keep-alive: two URLs on ONE curl connection (HTTP/1.1 connection reuse).
ka=$(curl -s -m 5 "http://127.0.0.1:${PORT}/kaA" "http://127.0.0.1:${PORT}/kaB")
echo "keep-alive -> $ka"
case "$ka" in *"/kaA"*"/kaB"*) ;; *) ok=0 ;; esac

# request with a body: the hello server ignores the body, so this asserts the
# request PARSES with a Content-Length body and round-trips (no hang).
body=$(curl -s -m 5 --data-binary "payload-42" "http://127.0.0.1:${PORT}/echo")
echo "body -> $body"
case "$body" in *"hello from jolt http"*) ;; *) ok=0 ;; esac

# chunked upload: curl -T - sends Transfer-Encoding: chunked and
# Expect: 100-continue, then waits ~1 s for the 100 unless the server sends it.
out=$(printf 'payload-chunked' | curl -s -m 5 -T - -w '\n%{time_total}' "http://127.0.0.1:${PORT}/upload")
t=$(printf '%s\n' "$out" | tail -n 1)
echo "chunked -> $(printf '%s\n' "$out" | head -n 1) (${t}s)"
case "$out" in *"hello from jolt http"*"/upload"*) ;; *) ok=0 ;; esac
awk -v t="$t" 'BEGIN { exit !(t < 0.9) }' || ok=0

kill "$PID" 2>/dev/null
wait "$PID" 2>/dev/null
echo "--- server output ---"; cat /tmp/jolt-http.out
[ "$ok" = 1 ] && echo "HTTP-SMOKE OK" || { echo "HTTP-SMOKE FAILED"; exit 1; }
