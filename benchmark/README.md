# Benchmarks

Compares plumeria against two minimal JVM Ring servers running the identical
handler, [Undertow](https://undertow.io/) (`minimal-ring-undertow/`) and
[Jetty](https://jetty.org) (`minimal-ring-jetty/`), and optionally against
[jolt-lang/ring-chez-adapter](https://github.com/jolt-lang/ring-chez-adapter),
the other HTTP server on Jolt. Endpoints are `GET /plaintext` and `GET /json`,
both fixed `Hello, World!` bodies. Workload is
[ApacheBench](https://httpd.apache.org/docs/2.4/programs/ab.html) (`ab`),
colocated with the servers.

Every server runs the **bare handler with no middleware**. What is measured is
the server; a middleware stack on one side would put its cost in that server's
column. The handler is `case` on `[:request-method :uri]` in all four
(`examples/bench_server.clj` for plumeria), and the same cells, ports and
settle rules as ring-chez-adapter's benchmark. Rows measured in one run on one
machine compare with each other; a row here against a row in ring-chez's
README does not, since the two machines differ (see the host caveat under
Findings). Its `run.sh` and drop probe are reused under the EPL-2.0, trimmed
of the SSE and WebSocket routes plumeria doesn't serve yet.

## Run

```sh
bb bench                                        # or benchmark/run.sh
RCA=~/dev/jolt-lang/ring-chez-adapter bb bench  # + ring-chez (:threads)
RCA=... RCA_STRATEGY=fibers bb bench            # + ring-chez (:fibers)
SERVERS="plumeria" bb bench                     # subset of undertow/jetty/plumeria/rca
JSON=1 bb bench                                 # add a /json pass
BIG=1 bb bench                                  # add the 32 MB GET and POST cells
N=2000 C_LIST="10" bb bench                     # quick smoke run
SETTLE=0 bb bench                               # don't wait for TIME_WAIT between cells
```

Requires `ab`, `curl`, `timeout`, `lsof`, the Clojure CLI with a JDK (for the
two references), and `jolt`. Defaults: undertow on :8080, plumeria on :8081,
jetty on :8082, ring-chez on :8083 (a port that already has a listener is
refused up front, and only listeners this run started are killed on exit),
`N=20000` requests (ring-chez's default; on stock macOS use `N=10000`, see
"Ephemeral ports"), concurrency 10 and 100, plain and keep-alive (`-k`)
modes. Each line prints req/s plus
p50/p99/max latency, and a `ka` line also prints how many of the requests ab
counted as keep-alive: every one short of `N` opened a new connection. Before
each cell the script waits (up to `SETTLE_MAX`, 90 s) for the machine's
TIME_WAIT entries to drain below `SETTLE_TW` (500).

`TIMEOUT` or a `<- client errors (stall?)` marker means the run hung or
dropped connections: a finding, not a script failure. `INCOMPLETE` means `ab`
gave up, and the marker says which: `CLIENT-PORTS` is the client running out
of ephemeral ports, a limit of the machine and not of the server (below). On
an `AB-FAILED` or `TIMEOUT` cell the script prints the server's own error
lines and, for a `plain` cell, re-runs the workload through
`probes/plain-drop-probe.py`, a raw-socket client that classifies every
connection on its own: every connection served, one accepted and never
answered (a real drop), or only connects that never landed (the client's port
table). `DIAGNOSE=0` skips it.

`BIG=1` adds plumeria-only cells: three timed `curl`s each of a 32 MB
`GET /big` (a fixed byte array), a 32 MB `POST /upload` (a streamed body,
`:stream-body`, counted as it arrives, the F.12 path) and a 32 MB
`POST /upload-buffered` (read whole before the handler, the P.2 path). A
non-200, a short body or a failed curl prints `FAILED` in place of a timing.
The references don't serve those routes.

## Micro

`bb bench-micro` (`benchmark/micro.clj`) times the parser and renderer on the
exact head ab sends with `-k`, warmed, microseconds per call. `run.sh` says
how fast a whole request is; this says where the time goes. Baseline
(2026-11-04, jolt v0.8.23-320 nightly, before the P.3 work):

| fn | us per call |
|---|---:|
| `parse/parse-head` | 10.57 |
| `parse/frame-body` | 18.77 |
| `parse/connection-tokens` | 9.73 |
| `response/render-bytes` | 5.86 |
| `response/dropped-headers` | 1.62 |

A request runs all five, so about 46 us of single-core work; with ten
connections spread over several carriers that is consistent with the 44 us
of 1/throughput the `ka c=10` cell measures.

After the P.3 pass (same date, same jolt): `analyze` 11.60 us in place of
the first three rows (parse-head 5.62, frame-body 6.75, connection-tokens
4.69 as separate views), `render-bytes` 3.47, `dropped-headers` 1.04.

## Ephemeral ports: read a `plain` failure here before blaming the server

In `plain` mode every request is its own connection and the server closes it,
so each leaves a TIME_WAIT entry for 2*MSL against the server's port, pinned by
the client's ephemeral port. A run of N requests needs N distinct ports inside
that window. Stock macOS has 16384 of them (49152-65535), a 30 s TIME_WAIT
and no loopback reuse, so a `N=20000` plain cell **cannot** complete there
whatever the server does (20000 > 16384; the 2000-request warmups drain
during the settle, but with `SETTLE=0` and four servers they count too, so
even `N=10000` can run short); Linux has 28232 and recycles loopback
entries. `run.sh` prints `INCOMPLETE ... CLIENT-PORTS`
for that case. To measure the server instead of the port table: lower `N`,
raise the range (`sysctl -w net.inet.ip.portrange.first=16384` on macOS), or
read the `ka` cells, which reuse their connections. The full trace, including
why a cell run straight after a `plain` one measures low until the entries
expire, is in ring-chez-adapter's `benchmark/README.md`.

## Findings (M-series Mac, jolt v0.8.23-320 nightly, JDK 25, colocated, `ab -n 10000`, 2026-11-04)

One run per cell, after the TIME_WAIT entries from the cell before had
drained (no settle ran out). `N=10000` rather than ring-chez's 20000 because
stock macOS's port table can't hold a 20000-request `plain` cell (above).
ring-chez-adapter at its `36ac49d` checkout.

**Host caveat.** This machine measures every server's `plain` cells at about
3k req/s, undertow included (3.2k, twice), where ring-chez's README reports
22 to 26k for undertow, 19 to 26k for jetty and 16k for its own adapter on an
M-series Mac with the same `ab` setup; its keep-alive JVM cells are 65 to
110k against 49 to 63k here. Something on this host caps connects at about
3k/s and runs the rest slower too. So rows in this table compare with each
other, not with ring-chez's table, and the `plain` column says nothing about
the servers.

| server | plain c=10 | ka c=10 | plain c=100 | ka c=100 |
|---|---:|---:|---:|---:|
| undertow | 3.2k | 57.4k | 3.3k | 58.6k |
| jetty | 3.0k | 55.3k | 3.1k | 62.9k |
| plumeria | 3.0k | 22.7k | 3.0k | 18.2k |
| ring-chez `:threads` | 3.0k | 43.6k | 2.5k | 1.1k |
| ring-chez `:fibers` | 2.9k | 17.7k | 3.0k | 17.2k |

`/json`, plain: undertow 3.2k / 3.4k, jetty 3.3k / 3.2k, plumeria 3.0k /
3.0k, ring-chez `:threads` 3.0k / 3.0k (c=10 / c=100; the `:fibers` pass ran
the plaintext cells only). The body is 27 bytes instead of 13 and nothing
else differs.

What the table says:

- **`plain` is this host's connect ceiling, not the servers.** Every server
  lands between 2.5k and 3.3k; see the caveat above.
- **`ka` is where the servers differ, and plumeria is the slow one.** Read as
  1/throughput at c=10 (ten connections across several carriers, so a budget
  of server time per request rather than a latency): about 44 us for
  plumeria (22.7k req/s), 23 us for ring-chez `:threads` (its handler runs on
  a worker thread), 17 to 18 us for the JVM servers, and 57 us for ring-chez
  `:fibers`, whose handler runs on the connection fiber as plumeria's does;
  at c=100 plumeria and ring-chez `:fibers` measure the same 18k. So the
  per-request path on a fiber (read, head parse, render, write, the deadline
  bookkeeping) is the cost to look at next: `P.3` in the ROADMAP, with the
  parser and renderer micro-measured there.
- **The `ka=` column shows plumeria's `:max-requests` default of 100.** Every
  hundredth response closes the connection and ab reconnects: 96 and 47 of
  10000 requests at c=10 and c=100. About 1%, invisible in the req/s, but a
  cap the JVM references don't have.
- **ring-chez `:threads` at `ka c=100` is unexplained.** 1.1k req/s with a
  7.3 s max and 41% of requests reconnecting in the matrix, and 948 req/s,
  8.8 s max, 39% when re-run alone after a settle. Its README reports 40.8 to
  43.5k for this cell at the same checkout (its keep-alive retirement fix,
  `c1cc881`, is in `36ac49d`), and the multi-second maxima look like SYN
  retransmit backoff on reconnects. Reported as measured, twice, with the
  cause not established; it is not a plumeria result.

32 MB over loopback, plumeria only (`BIG=1`), three curls each: `GET /big`
0.024 to 0.028 s; `POST /upload`, the streamed F.12 path, 0.886 to 0.893 s;
`POST /upload-buffered`, read whole through `read-body!` (the P.2 path),
0.901 to 0.913 s. Both POSTs are bounded by curl's send and the 64 KB socket
reads; the buffered one was 2.3 to 2.5 s before `P.2`.

**After P.3** (2026-11-04, same host, load under 4, plumeria alone, two
back-to-back rounds against `main` at `1472160`): `ka c=10` 17.8-20.1k on
`main`, 24.8-27.6k after; `ka c=100` 20.2-20.8k on `main`, 25.5-26.3k after,
p99 29-36 ms down to 18-21 ms. The bare `jolt.socket` + fibers floor
measured 42-45k in the same rounds. 32 MB GET and POST cells unchanged
(GET 0.019-0.026 s, POST 0.88-0.91 s streamed and buffered).
