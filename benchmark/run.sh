#!/usr/bin/env bash
# ab benchmark matrix: plumeria against minimal Undertow and Jetty references,
# and against jolt-lang/ring-chez-adapter when RCA points at its checkout.
#
#   benchmark/run.sh                        # full matrix: undertow jetty plumeria
#   RCA=~/dev/jolt-lang/ring-chez-adapter benchmark/run.sh   # + ring-chez (:threads)
#   RCA=... RCA_STRATEGY=fibers benchmark/run.sh             # + ring-chez (:fibers)
#   SERVERS="plumeria" benchmark/run.sh     # subset of undertow/jetty/plumeria/rca
#   N=2000 C_LIST="10" benchmark/run.sh     # quick smoke run
#   JSON=1 benchmark/run.sh                 # add a /json pass
#   BIG=1 benchmark/run.sh                  # add the 32 MB GET and POST cells (plumeria)
#   GZIP=1 benchmark/run.sh                 # add the wrap-gzip ka cells (plumeria)
#   TLS=1 benchmark/run.sh                  # add HTTPS cells (plumeria, ab -f TLS1.2, and
#                                           # parallel openssl s_time; OPENSSL=path to pick one)
#   STATIC=1 benchmark/run.sh               # add the wrap-static cells (plumeria;
#                                           # PLUMERIA_FILE_THREADS=n sets :file-threads)
#   SETTLE=0 benchmark/run.sh               # don't wait for TIME_WAIT between cells
#
# Every server runs the SAME bare handler with no middleware (GET /plaintext,
# GET /json), so what is measured is the server and not a middleware stack.
#
# Adapted from jolt-lang/ring-chez-adapter's benchmark/run.sh (EPL-2.0): the
# cell runner, the TIME_WAIT settle and the failure diagnosis are its; the
# server set and the BIG cells are plumeria's.
#
# Requires: ab (ApacheBench), curl, timeout, lsof, the Clojure CLI (for the JVM
# references), jolt; TLS=1 also needs OpenSSL 3's openssl. Results print to stdout; server logs go to mktemp files
# named on startup.

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
UNDERTOW_DIR="$ROOT/benchmark/minimal-ring-undertow"
JETTY_DIR="$ROOT/benchmark/minimal-ring-jetty"
JOLT="${JOLT:-jolt}"

UNDERTOW_PORT="${UNDERTOW_PORT:-8080}"
PLUMERIA_PORT="${PLUMERIA_PORT:-8081}"
JETTY_PORT="${JETTY_PORT:-8082}"
RCA_PORT="${RCA_PORT:-8083}"
RCA="${RCA:-}"                   # ring-chez-adapter checkout; empty = not in the matrix
RCA_STRATEGY="${RCA_STRATEGY:-threads}"
SERVERS="${SERVERS:-undertow jetty plumeria${RCA:+ rca}}"
N="${N:-20000}"
C_LIST="${C_LIST:-10 100}"
AB_TIMEOUT="${AB_TIMEOUT:-90}"   # per-run cap; a stalled run is reported as TIMEOUT
DIAGNOSE="${DIAGNOSE:-1}"        # on an ab failure, ask the server directly (0 to skip)
SETTLE="${SETTLE:-1}"            # wait for TIME_WAIT to drain before each cell (0 to skip)
SETTLE_TW="${SETTLE_TW:-500}"    # ...down to this many entries
SETTLE_MAX="${SETTLE_MAX:-90}"   # ...for at most this many seconds
PROBE="$ROOT/benchmark/probes/plain-drop-probe.py"

RCA_LABEL="ring-chez-${RCA_STRATEGY}"
# `mktemp -t PREFIX` is the BSD spelling and GNU reads it as a template, so a
# full template under TMPDIR is the spelling both accept.
LOG_DIR="$(mktemp -d "${TMPDIR:-/tmp}/plumeria-bench.XXXXXX")"
UNDERTOW_LOG="$LOG_DIR/undertow.log"
JETTY_LOG="$LOG_DIR/jetty.log"
PLUMERIA_LOG="$LOG_DIR/plumeria.log"
RCA_LOG="$LOG_DIR/ring-chez.log"
UNDERTOW_PID=""
JETTY_PID=""
PLUMERIA_PID=""
RCA_PID=""
BIG_FILE=""
STARTED=0                        # set after preflight: only then are the ports ours to kill

wants() { case " $SERVERS " in *" $1 "*) return 0;; *) return 1;; esac; }

# Fixed ports, so a cell is comparable with ring-chez's table. A port that
# already has a listener is refused up front: otherwise the bench server fails
# to bind, wait_up's curl is answered by the stranger, and the matrix measures
# (and cleanup later kills) the wrong program.
listener_pids() { lsof -nP -iTCP:"$1" -sTCP:LISTEN -t 2>/dev/null || true; }

preflight() {
  local name port busy=0
  for name in undertow jetty plumeria rca; do
    wants "$name" || continue
    case "$name" in
      undertow) port="$UNDERTOW_PORT";; jetty) port="$JETTY_PORT";;
      plumeria) port="$PLUMERIA_PORT";; rca) port="$RCA_PORT";;
    esac
    if [ -n "$(listener_pids "$port")" ]; then
      echo "port $port ($name) already has a listener (pid $(listener_pids "$port" | tr '\n' ' ')); refusing to run" >&2
      busy=1
    fi
  done
  if [ -n "${TLS:-}" ] && wants plumeria && [ -n "$(listener_pids "${PLUMERIA_TLS_PORT:-8444}")" ]; then
    echo "port ${PLUMERIA_TLS_PORT:-8444} (plumeria https) already has a listener; refusing to run" >&2
    busy=1
  fi
  [ "$busy" = 0 ] || exit 2
}

log_for_port() {
  case "$1" in
    "$UNDERTOW_PORT") echo "$UNDERTOW_LOG";;
    "$JETTY_PORT")    echo "$JETTY_LOG";;
    "$PLUMERIA_PORT") echo "$PLUMERIA_LOG";;
    "$RCA_PORT")      echo "$RCA_LOG";;
  esac
}

# ab aborts its ENTIRE run over a single connection that is never answered, so
# `AB-FAILED` on its own cannot tell a wedged server from a healthy one that
# dropped one connection in thousands. Ask the server the same question without
# ab: its own error lines (plumeria's :on-error default prints one line per
# server-side failure; ring-chez prints `fault:`), then a raw-socket client over
# the identical plain workload, which classifies every connection on its own.
diagnose() { # port mode
  local port="$1" mode="$2" log faults probe rc result verdict
  [ "$DIAGNOSE" = "1" ] || return 0
  log="$(log_for_port "$port")"
  if [ -n "$log" ] && [ -f "$log" ]; then
    faults=0
    if grep -qE "^plumeria: |fault:" "$log" 2>/dev/null; then
      faults="$(grep -cE "^plumeria: |fault:" "$log")"
    fi
    if [ "$faults" -gt 0 ]; then
      printf '%22s server log: %s error line(s); last: %s\n' "" "$faults" \
        "$(grep -E "^plumeria: |fault:" "$log" | tail -1 | head -c 100)"
    else
      printf '%22s server log: no error lines — the server reported nothing\n' ""
    fi
  fi
  if [ "$mode" = "plain" ] && [ -x "$PROBE" ] && command -v python3 >/dev/null 2>&1; then
    # capped like every ab run: against a wedged server every connection waits
    # out its own TIMEOUT, and an uncapped probe would hang the matrix
    probe="$(PORT="$port" N="$N" C=10 timeout "$AB_TIMEOUT" python3 "$PROBE" 2>&1)" && rc=0 || rc=$?
    result="$(grep "^RESULT" <<<"$probe" || tail -1 <<<"$probe")"
    case "${rc:-0}" in
      0) verdict="the server served every connection; ab aborted on its own";;
      1) verdict="connections really were accepted and never answered";;
      2) verdict="only connects failed — the CLIENT ran out of 4-tuples, not a server fault";;
      124) result="no completion within ${AB_TIMEOUT}s"
           verdict="the server stopped answering this client too — a real stall, not one dropped conn";;
      *) verdict="the probe itself failed to run";;
    esac
    printf '%22s non-ab probe: %s -> %s\n' "" "$result" "$verdict"
  fi
  return 0
}

# Only listeners: after preflight, a listener on one of our ports is a server
# this script started (the JVM ones are grandchildren of the subshell, so the
# PID kill above doesn't reach them). A client socket that happens to use the
# port number is never touched.
kill_port() {
  local pids
  pids="$(listener_pids "$1")"
  [ -n "$pids" ] && kill $pids 2>/dev/null || true
}

cleanup() {
  [ -n "$UNDERTOW_PID" ] && kill "$UNDERTOW_PID" 2>/dev/null || true
  [ -n "$JETTY_PID" ] && kill "$JETTY_PID" 2>/dev/null || true
  [ -n "$PLUMERIA_PID" ] && kill "$PLUMERIA_PID" 2>/dev/null || true
  [ -n "$RCA_PID" ] && kill "$RCA_PID" 2>/dev/null || true
  if [ "$STARTED" = 1 ]; then
    kill_port "$UNDERTOW_PORT"
    kill_port "$JETTY_PORT"
    kill_port "$PLUMERIA_PORT"
    kill_port "$RCA_PORT"
  fi
  [ -n "$BIG_FILE" ] && rm -f "$BIG_FILE" || true
}
trap cleanup EXIT
trap 'cleanup; exit 130' INT TERM

wait_up() { # port label logfile
  local port="$1" label="$2" log="$3" i
  for i in $(seq 1 60); do
    if curl -s -m 1 "http://127.0.0.1:$port/plaintext" >/dev/null 2>&1; then
      echo "$label up on :$port (log: $log)" >&2
      return 0
    fi
    sleep 1
  done
  echo "$label did not start; log: $log" >&2
  return 1
}

# Every connection a cell opens and the server closes leaves a TIME_WAIT entry
# on the server side of the loopback 4-tuple for 2*MSL; the next cell's connect
# on a reused ephemeral port lands on it and waits out a retransmit, and one
# such connect is the whole tail of a run. Let them expire between cells.
time_wait_count() {
  if command -v ss >/dev/null 2>&1; then
    ss -Htan state time-wait 2>/dev/null | wc -l | tr -d ' '
  else
    netstat -an 2>/dev/null | grep -c TIME_WAIT || true
  fi
}

settle() {
  local i tw
  [ "$SETTLE" = "1" ] || return 0
  for i in $(seq 1 "$SETTLE_MAX"); do
    tw="$(time_wait_count)"
    [ "${tw:-0}" -le "$SETTLE_TW" ] && return 0
    sleep 1
  done
  printf '%22s (still %s TIME_WAIT entries after %ss; the next cell may stall on a reused port)\n' \
    "" "$tw" "$SETTLE_MAX"
}

run_ab() { # label port mode c [path] [header]   (mode: plain|ka)
  local label="$1" port="$2" mode="$3" c="$4" path="${5:-/plaintext}" hdr="${6:-}" out rc rps p50 p99 max ka note=""
  local flags=(-n "$N" -c "$c") scheme="${AB_SCHEME:-http}"
  if [ "$mode" = "ka" ]; then flags+=(-k); fi
  if [ "$scheme" = "https" ]; then flags+=(-f TLS1.2); fi
  if [ -n "$hdr" ]; then flags+=(-H "$hdr"); fi
  settle
  out=$(timeout "$AB_TIMEOUT" ab "${flags[@]}" "$scheme://127.0.0.1:$port$path" 2>&1) && rc=0 || rc=$?
  if [ "$rc" -eq 0 ]; then
    if grep -qE "apr_socket_recv|timed out|Connection reset|Broken pipe" <<<"$out"; then
      note="  <- client errors (stall?)"
    fi
    rps=$(awk '/Requests per second/{print $4}' <<<"$out")
    p50=$(awk '$1=="50%"{print $2}' <<<"$out")
    p99=$(awk '$1=="99%"{print $2}' <<<"$out")
    max=$(awk '$1=="100%"{print $2}' <<<"$out")
    # in a ka cell, requests ab did NOT count as keep-alive each opened a new
    # connection: a server declining keep-alive shows up here and nowhere else
    ka=""
    if [ "$mode" = "ka" ]; then
      ka="  ka=$(awk '/Keep-Alive requests/{print $3}' <<<"$out")/$N"
    fi
    printf '%-18s %-5s c=%-4s %10s req/s  p50=%-4sms p99=%-5sms max=%-5sms%s%s\n' \
      "$label" "$mode" "$c" "$rps" "$p50" "$p99" "$max" "$ka" "$note"
  elif [ "$rc" -eq 124 ]; then
    printf '%-18s %-5s c=%-4s %10s  <- no completion within %ss\n' \
      "$label" "$mode" "$c" "TIMEOUT" "$AB_TIMEOUT"
    diagnose "$port" "$mode"
  else
    # ab gave up on its own, which is NOT a server that stopped answering. The
    # common one in `plain` mode is the CLIENT running out of 4-tuples (macOS
    # ships 16384 ephemeral ports and no loopback TIME_WAIT reuse, so the stock
    # N=20000 plain cells cannot complete there whatever the server does).
    if grep -qE "apr_socket_connect|Can.t assign requested address|Address already in use" <<<"$out"; then
      note="CLIENT-PORTS"
    else
      note="AB-FAILED"
    fi
    printf '%-18s %-5s c=%-4s %10s  <- %s (ab exit %s): %s\n' \
      "$label" "$mode" "$c" "INCOMPLETE" "$note" "$rc" \
      "$(grep -m1 -E "^(apr_|Test aborted|socket:)" <<<"$out" | head -c 120)"
    if [ "$note" = "AB-FAILED" ]; then diagnose "$port" "$mode"; fi
  fi
}

# The large-transfer cells (plumeria only: the references don't serve these
# routes): three timed curls each of a 32 MB GET /big, a 32 MB POST /upload
# (a streamed body, F.12) and a 32 MB POST /upload-buffered (read whole before
# the handler, the P.2 path). A non-200, a short body or a failed curl prints
# FAILED with what came back instead of a timing.
BIG_BYTES=33554432
big_get() { # label port
  local label="$1" port="$2" i out code size t
  for i in 1 2 3; do
    out=$(curl -s -m 120 -o /dev/null -w '%{http_code} %{size_download} %{time_total}' "http://127.0.0.1:$port/big" 2>&1) || out="000 0 curl-exit-$?"
    read -r code size t <<<"$out"
    if [ "$code" = "200" ] && [ "$size" = "$BIG_BYTES" ]; then
      printf '%-18s %-5s %-16s %10ss\n' "$label" "GET" "/big 32MB" "$t"
    else
      printf '%-18s %-5s %-16s %10s  <- FAILED: %s\n' "$label" "GET" "/big 32MB" "" "$out"
    fi
  done
}
big_post() { # label port path
  local label="$1" port="$2" path="$3" i out body code t
  for i in 1 2 3; do
    out=$(curl -s -m 120 --data-binary @"$BIG_FILE" -w '\n%{http_code} %{time_total}' "http://127.0.0.1:$port$path" 2>&1) || out="$(printf '\n000 curl-exit-%s' "$?")"
    body="$(head -n1 <<<"$out")"
    read -r code t <<<"$(tail -n1 <<<"$out")"
    if [ "$code" = "200" ] && [ "$body" = "count $BIG_BYTES" ]; then
      printf '%-18s %-5s %-16s %10ss\n' "$label" "POST" "$path 32MB" "$t"
    else
      printf '%-18s %-5s %-16s %10s  <- FAILED: %s %s\n' "$label" "POST" "$path 32MB" "" "$code" "$(head -c 80 <<<"$body")"
    fi
  done
}
run_big() { # label port
  big_get "$1" "$2"
  big_post "$1" "$2" /upload
  big_post "$1" "$2" /upload-buffered
}

echo "n=$N  c_list='$C_LIST'  servers='$SERVERS'${RCA:+  rca=$RCA ($RCA_STRATEGY)}  logs=$LOG_DIR"
preflight
STARTED=1

PORTS=""
if wants undertow; then
  (cd "$UNDERTOW_DIR" && PORT="$UNDERTOW_PORT" clojure -M:run >"$UNDERTOW_LOG" 2>&1) &
  UNDERTOW_PID=$!
  PORTS="$PORTS $UNDERTOW_PORT"
fi
if wants jetty; then
  (cd "$JETTY_DIR" && PORT="$JETTY_PORT" clojure -M:run >"$JETTY_LOG" 2>&1) &
  JETTY_PID=$!
  PORTS="$PORTS $JETTY_PORT"
fi
if wants plumeria; then
  if [ -n "${STATIC:-}" ]; then
    # wrap-static fixtures: a 12,000-byte stylesheet (held in memory, gzip
    # copy) and a 64 MiB file (sent from disk through the disk pool)
    STATIC_DIR="$LOG_DIR/static"
    mkdir -p "$STATIC_DIR"
    # written whole first: `| head -c` would end the loop with SIGPIPE, which
    # pipefail turns into an exit
    for i in $(seq 1 600); do printf '.c%d{color:#%06x;margin:0 auto}\n' "$i" "$i"; done >"$STATIC_DIR/app.full"
    head -c 12000 "$STATIC_DIR/app.full" >"$STATIC_DIR/app.css" && rm "$STATIC_DIR/app.full"
    dd if=/dev/urandom of="$STATIC_DIR/big.bin" bs=1048576 count=64 2>/dev/null
    export PLUMERIA_STATIC_DIR="$STATIC_DIR"
  fi
  if [ -n "${TLS:-}" ]; then
    export PLUMERIA_TLS_DIR="$ROOT/test/resources/tls" PLUMERIA_TLS_PORT="${PLUMERIA_TLS_PORT:-8444}"
  fi
  (cd "$ROOT" && PORT="$PLUMERIA_PORT" JOLT_PWD="$ROOT" JOLT_QUIET=1 "$JOLT" -m bench-server >"$PLUMERIA_LOG" 2>&1) &
  PLUMERIA_PID=$!
  PORTS="$PORTS $PLUMERIA_PORT"
fi
if wants rca; then
  if [ -z "$RCA" ] || [ ! -f "$RCA/deps.edn" ]; then
    echo "rca is in SERVERS but RCA does not point at a ring-chez-adapter checkout" >&2
    exit 2
  fi
  (cd "$RCA" && PORT="$RCA_PORT" STRATEGY="$RCA_STRATEGY" JOLT_PWD="$RCA" JOLT_QUIET=1 "$JOLT" -M:bench >"$RCA_LOG" 2>&1) &
  RCA_PID=$!
  PORTS="$PORTS $RCA_PORT"
fi

if wants undertow; then wait_up "$UNDERTOW_PORT" undertow "$UNDERTOW_LOG"; fi
if wants jetty; then wait_up "$JETTY_PORT" jetty "$JETTY_LOG"; fi
if wants plumeria; then wait_up "$PLUMERIA_PORT" plumeria "$PLUMERIA_LOG"; fi
if wants rca; then wait_up "$RCA_PORT" "$RCA_LABEL" "$RCA_LOG"; fi

# warmup every server before timing
for port in $PORTS; do
  ab -n 2000 -c 10 "http://127.0.0.1:$port/plaintext" >/dev/null 2>&1 || true
done

printf '%-18s %-5s %-8s %12s\n' SERVER MODE CONC 'REQ/S'
for c in $C_LIST; do
  for mode in plain ka; do
    if wants undertow; then run_ab undertow "$UNDERTOW_PORT" "$mode" "$c"; fi
    if wants jetty; then run_ab jetty "$JETTY_PORT" "$mode" "$c"; fi
    if wants plumeria; then run_ab plumeria "$PLUMERIA_PORT" "$mode" "$c"; fi
    if wants rca; then run_ab "$RCA_LABEL" "$RCA_PORT" "$mode" "$c"; fi
  done
done

if [ -n "${JSON:-}" ]; then
  echo
  echo "--- /json ---"
  for c in $C_LIST; do
    if wants undertow; then run_ab undertow "$UNDERTOW_PORT" plain "$c" /json; fi
    if wants jetty; then run_ab jetty "$JETTY_PORT" plain "$c" /json; fi
    if wants plumeria; then run_ab plumeria "$PLUMERIA_PORT" plain "$c" /json; fi
    if wants rca; then run_ab "$RCA_LABEL" "$RCA_PORT" plain "$c" /json; fi
  done
fi

# The gzip cells (plumeria only): the same 12.6 KB JSON page served bare
# (/page), through wrap-gzip to a client that sends no Accept-Encoding (the
# middleware's cost when it declines) and through wrap-gzip to a gzip client
# (compression per request). ka only, since plain is the connect ceiling.
# HTTPS cells (plumeria): keep-alive /plaintext over TLS next to the same
# run's plaintext cell, and new connections (no -k: one handshake per request)
# ab is one single-threaded client, and its TLS new-connection rate tops out
# near 300/s on its own side (P.4: the server waits on ab between handshake
# flights). This cell runs PROCS parallel `openssl s_time -new` clients for
# STIME_SECS each, one new TLS 1.2 connection plus a GET /plaintext per
# connection, and prints their summed rate.
OPENSSL="${OPENSSL:-}"
if [ -z "$OPENSSL" ]; then
  for o in /opt/homebrew/opt/openssl@3/bin/openssl /usr/local/opt/openssl@3/bin/openssl; do
    if [ -x "$o" ]; then OPENSSL="$o"; break; fi
  done
  OPENSSL="${OPENSSL:-openssl}"
fi
stime_new() { # label port procs
  local label="$1" port="$2" procs="$3" secs="${STIME_SECS:-8}" out pids=() p
  out="$(mktemp -d)"
  for i in $(seq 1 "$procs"); do
    "$OPENSSL" s_time -connect "127.0.0.1:$port" -new -time "$secs" -tls1_2 -www /plaintext \
      >"$out/$i" 2>&1 &
    pids+=("$!")
  done
  # only the clients: a bare wait would also wait on the servers started above
  for p in "${pids[@]}"; do wait "$p" || true; done
  awk -v label="$label" -v procs="$procs" -v secs="$secs" '
    / real seconds,/ { n += $1; ok++; if ($7 + 0 == 0) empty++ }
    END {
      if (ok != procs || empty) { printf "%-18s s_time x%d FAILED (%d of %d reported, %d read nothing)\n", label, procs, ok, procs, empty; exit }
      printf "%-18s s_time x%d new  %8.1f conn/s  (%d connections in %ds)\n", label, procs, n / secs, n, secs
    }' "$out"/*
  rm -rf "$out"
}
if [ -n "${TLS:-}" ] && wants plumeria; then
  # bench_server prints this once the HTTPS listener is bound (wait_up's
  # plain-http probe can't speak to it)
  for _ in $(seq 1 60); do grep -q '^tls listening on' "$PLUMERIA_LOG" && break; sleep 1; done
  echo
  echo "--- HTTPS (F.7): /plaintext over TLS 1.2 (ECDSA P-256), plumeria ---"
  ab -n 2000 -c 10 -k -f TLS1.2 "https://127.0.0.1:$PLUMERIA_TLS_PORT/plaintext" >/dev/null 2>&1 || true
  for c in $C_LIST; do
    run_ab "plumeria http" "$PLUMERIA_PORT" ka "$c"
    AB_SCHEME=https run_ab "plumeria https" "$PLUMERIA_TLS_PORT" ka "$c"
  done
  AB_SCHEME=https run_ab "plumeria https" "$PLUMERIA_TLS_PORT" plain 10
  stime_new "plumeria https" "$PLUMERIA_TLS_PORT" 10
fi

GZ_AE="Accept-Encoding: gzip"
gzip_size() { # port path [header]: status, bytes on the wire, Content-Encoding
  curl -s -o /dev/null ${3:+-H "$3"} -w '%{http_code} %{size_download}B %header{content-encoding}' \
    "http://127.0.0.1:$1$2" 2>&1 || echo "curl failed"
}
if [ -n "${GZIP:-}" ] && wants plumeria; then
  echo
  echo "--- wrap-gzip: GET /page (bare), /page-gz without and with Accept-Encoding: gzip (plumeria, ka) ---"
  printf '%-18s %s\n' "page" "$(gzip_size "$PLUMERIA_PORT" /page)"
  printf '%-18s %s\n' "page-gz no-ae" "$(gzip_size "$PLUMERIA_PORT" /page-gz)"
  printf '%-18s %s\n' "page-gz gzip" "$(gzip_size "$PLUMERIA_PORT" /page-gz "$GZ_AE")"
  ab -n 2000 -c 10 -k -H "$GZ_AE" "http://127.0.0.1:$PLUMERIA_PORT/page-gz" >/dev/null 2>&1 || true
  for c in $C_LIST; do
    run_ab "page" "$PLUMERIA_PORT" ka "$c" /page
    run_ab "page-gz no-ae" "$PLUMERIA_PORT" ka "$c" /page-gz
    run_ab "page-gz gzip" "$PLUMERIA_PORT" ka "$c" /page-gz "$GZ_AE"
  done
fi

# The static cells (plumeria only): a cached 12 KB stylesheet, its 304
# revalidation, a 64 MiB file sent from disk (MB/s from ab's transfer rate),
# and /plaintext measured alone and while 20 clients download the big file.
big_ab() { # label c n path
  local out rc rps rate
  settle
  out=$(timeout "$AB_TIMEOUT" ab -n "$3" -c "$2" -k "http://127.0.0.1:$PLUMERIA_PORT$4" 2>&1) && rc=0 || rc=$?
  if [ "$rc" -eq 0 ] && ! grep -q "Non-2xx" <<<"$out"; then
    rps=$(awk '/Requests per second/{print $4}' <<<"$out")
    rate=$(awk '/Transfer rate/{printf "%.0f", $3/1024}' <<<"$out")
    printf '%-18s %-5s c=%-4s %10s req/s  %s MB/s\n' "$1" ka "$2" "$rps" "$rate"
  else
    printf '%-18s %-5s c=%-4s %10s  <- FAILED (ab exit %s)\n' "$1" ka "$2" "" "$rc"
  fi
}
if [ -n "${STATIC:-}" ] && wants plumeria; then
  echo
  echo "--- wrap-static (plumeria, ka; file-threads=${PLUMERIA_FILE_THREADS:-default}) ---"
  CSS_TAG=$(curl -sI "http://127.0.0.1:$PLUMERIA_PORT/static/app.css" | awk 'tolower($1)=="etag:"{print $2}' | tr -d '\r')
  printf '%-18s %s\n' "app.css" "$(gzip_size "$PLUMERIA_PORT" /static/app.css)"
  printf '%-18s %s\n' "app.css 304" "$(gzip_size "$PLUMERIA_PORT" /static/app.css "If-None-Match: $CSS_TAG")"
  printf '%-18s %s\n' "big.bin" "$(gzip_size "$PLUMERIA_PORT" /static/big.bin)"
  ab -n 2000 -c 10 -k "http://127.0.0.1:$PLUMERIA_PORT/static/app.css" >/dev/null 2>&1 || true
  for c in $C_LIST; do
    run_ab "static-css" "$PLUMERIA_PORT" ka "$c" /static/app.css
    run_ab "static-304" "$PLUMERIA_PORT" ka "$c" /static/app.css "If-None-Match: $CSS_TAG"
  done
  big_ab "static-big 64MB" 10 100 /static/big.bin
  run_ab "plaintext alone" "$PLUMERIA_PORT" ka 10
  ab -n 300 -c 20 -k "http://127.0.0.1:$PLUMERIA_PORT/static/big.bin" >/dev/null 2>&1 &
  DL_PID=$!
  sleep 1
  run_ab "plaintext +20 dl" "$PLUMERIA_PORT" ka 10
  if kill -0 "$DL_PID" 2>/dev/null; then dl_note="downloads still running at the end"; else dl_note="downloads FINISHED before the cell ended: rerun with more"; fi
  wait "$DL_PID" || true
  printf '%-18s %s\n' "" "($dl_note)"
fi

if [ -n "${BIG:-}" ] && wants plumeria; then
  echo
  echo "--- 32 MB GET /big, POST /upload (streamed), POST /upload-buffered (plumeria; three timed curls each) ---"
  BIG_FILE="$(mktemp "${TMPDIR:-/tmp}/plumeria-32m.XXXXXX")"
  dd if=/dev/zero of="$BIG_FILE" bs=1048576 count=32 2>/dev/null
  run_big plumeria "$PLUMERIA_PORT"
fi
