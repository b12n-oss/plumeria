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
settle rules as ring-chez-adapter's benchmark, so a row here is comparable
with a row in its README. Its `run.sh` and drop probe are reused under the
EPL-2.0, trimmed of the SSE and WebSocket routes plumeria doesn't serve yet.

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
jetty on :8082, ring-chez on :8083, `N=20000` requests, concurrency 10 and
100, plain and keep-alive (`-k`) modes. Each line prints req/s plus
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
`GET /big` (a fixed byte array) and a 32 MB `POST /upload` (a streamed body,
`:stream-body`, counted as it arrives). The references don't serve those
routes.

## Ephemeral ports: read a `plain` failure here before blaming the server

In `plain` mode every request is its own connection and the server closes it,
so each leaves a TIME_WAIT entry for 2*MSL against the server's port, pinned by
the client's ephemeral port. A run of N requests needs N distinct ports inside
that window. Stock macOS has 16384 of them (49152-65535), a 30 s TIME_WAIT
and no loopback reuse, so the stock `N=20000` plain cells **cannot** complete
there whatever the server does (2000 warmup + 20000 > 16384); Linux has 28232
and recycles loopback entries. `run.sh` prints `INCOMPLETE ... CLIENT-PORTS`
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

| server | plain c=10 | ka c=10 | plain c=100 | ka c=100 |
|---|---:|---:|---:|---:|
| undertow | 3.2k | 57.4k | 3.3k | 58.6k |
| jetty | 3.0k | 55.3k | 3.1k | 62.9k |
| plumeria | 3.0k | 22.7k | 3.0k | 18.2k |
| ring-chez `:threads` | 3.0k | 43.6k | 2.5k | 1.1k |
| ring-chez `:fibers` | 2.9k | 17.7k | 3.0k | 17.2k |

`/json`, plain: undertow 3.2k / 3.4k, jetty 3.3k / 3.2k, plumeria 3.0k /
3.0k, ring-chez `:threads` 3.0k / 3.0k (c=10 / c=100). The body is 27 bytes
instead of 13 and nothing else differs.

What the table says:

- **`plain` is the connect-and-close cost, not the server.** Every server
  lands between 2.5k and 3.3k whatever its runtime; plumeria's 3.0k is level
  with the JVM references. ab opens a connection per request here, and the
  kernel's handshake and the server's close dominate.
- **`ka` is where the servers differ, and plumeria is the slow one.** Keeping
  the connection, each request costs plumeria about 44 us at c=10 (22.7k
  req/s), ring-chez `:threads` 23 us (its handler runs on a worker thread),
  and the JVM servers 17 to 18 us. ring-chez `:fibers`, whose handler also
  runs on the connection fiber, measures the same band as plumeria (17.7k).
  So the per-request path on a fiber (read, head parse, render, write, the
  deadline bookkeeping) is the cost to look at next: `P.3` in the ROADMAP.
- **The `ka=` column shows plumeria's `:max-requests` default of 100.** Every
  hundredth response closes the connection and ab reconnects: 96 and 47 of
  10000 requests at c=10 and c=100. About 1%, invisible in the req/s, but a
  cap the JVM references don't have.
- **ring-chez `:threads` at `ka c=100` measured 1.1k req/s with a 7.3 s max
  and 41% of requests reconnecting.** That is its worker-pool rotation under
  100 connections sharing 10 workers (its README describes the mechanism and
  a fix in a later version); it is reported as measured here, on this
  checkout, and is not a plumeria result.

32 MB over loopback, plumeria only (`BIG=1`), three curls each: `GET /big`
0.023 to 0.033 s, `POST /upload` (streamed body) 0.89 to 0.90 s. The POST
side is bounded by curl's send and the 64 KB socket reads, not by copying
since `P.2`.
