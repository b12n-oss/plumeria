#!/usr/bin/env bash
# Keep-alive throughput of two plumeria checkouts on one machine, so a change
# between them isn't a change of machine. Each side runs examples/bench_server.clj
# (the head's copy on both, so the endpoints match) and `ab -k` hits
# /plaintext at each concurrency. Rounds alternate which side goes first.
# Prints a markdown table: every round, then the medians and head/base.
#
#   benchmark/compare.sh <base-dir> <head-dir>
#   ROUNDS=3 N=20000 CONCURRENCY="1 10" JOLT=jolt benchmark/compare.sh ...
#
# Used by .github/workflows/bench.yml; runs the same locally.
set -euo pipefail

base=$(cd "$1" && pwd); head=$(cd "$2" && pwd)
ROUNDS=${ROUNDS:-3}; N=${N:-20000}; CONCURRENCY=${CONCURRENCY:-"1 10"}
JOLT=${JOLT:-jolt}; BASE_PORT=${BASE_PORT:-18181}; HEAD_PORT=${HEAD_PORT:-18182}
command -v ab >/dev/null || { echo "compare.sh: ab not found (apache2-utils / httpd)" >&2; exit 1; }

# one harness: the head's bench server on both sides
if [ "$base" != "$head" ]; then
  cp "$head/examples/bench_server.clj" "$base/examples/bench_server.clj"
fi

pids=()
cleanup() { for p in "${pids[@]}"; do kill "$p" 2>/dev/null || true; done; }
trap cleanup EXIT

start() { # dir port
  (cd "$1" && PORT=$2 JOLT_PWD="$1" JOLT_QUIET=1 JOLT_AOT_CACHE=0 exec "$JOLT" -m bench-server) \
    > "$1/.compare-server.log" 2>&1 &
  pids+=($!)
  for _ in $(seq 1 120); do
    curl -sf "http://127.0.0.1:$2/plaintext" >/dev/null 2>&1 && return 0
    sleep 0.5
  done
  echo "compare.sh: the server in $1 didn't answer on $2" >&2
  cat "$1/.compare-server.log" >&2
  exit 1
}
start "$base" "$BASE_PORT"
start "$head" "$HEAD_PORT"

rps() { # port c
  ab -q -k -n "$N" -c "$2" "http://127.0.0.1:$1/plaintext" 2>/dev/null \
    | awk '/^Requests per second/ {print $4}'
}
# warm both
for c in $CONCURRENCY; do rps "$BASE_PORT" "$c" >/dev/null; rps "$HEAD_PORT" "$c" >/dev/null; done

results=$(mktemp)
for r in $(seq 1 "$ROUNDS"); do
  if [ $((r % 2)) -eq 1 ]; then order="base head"; else order="head base"; fi
  for c in $CONCURRENCY; do
    for side in $order; do
      if [ "$side" = base ]; then port=$BASE_PORT; else port=$HEAD_PORT; fi
      echo "$r $c $side $(rps "$port" "$c")" >> "$results"
    done
  done
done

load=$( (sysctl -n vm.loadavg 2>/dev/null || cut -d' ' -f1-3 /proc/loadavg) | tr -d '{}' )
echo "Keep-alive /plaintext, ab -k -n $N, $ROUNDS rounds, load after: $load"
echo
echo "| round | c | base req/s | head req/s |"
echo "|---|---:|---:|---:|"
awk '{v[$1" "$2" "$3]=$4; k[$1" "$2]=1} END {for (x in k) {split(x,a," "); print a[1], a[2], v[x" base"], v[x" head"]}}' "$results" \
  | sort -n -k1 -k2 | awk '{printf "| %s | %s | %.0f | %.0f |\n", $1, $2, $3, $4}'
echo
echo "| c | base median | head median | head / base |"
echo "|---:|---:|---:|---:|"
for c in $CONCURRENCY; do
  med() { awk -v c="$c" -v s="$1" '$2==c && $3==s {print $4}' "$results" | sort -n | awk '{a[NR]=$1} END {print (NR%2 ? a[(NR+1)/2] : (a[NR/2]+a[NR/2+1])/2)}'; }
  b=$(med base); h=$(med head)
  awk -v c="$c" -v b="$b" -v h="$h" 'BEGIN {printf "| %s | %.0f | %.0f | %.3f |\n", c, b, h, h/b}'
done
rm -f "$results"
