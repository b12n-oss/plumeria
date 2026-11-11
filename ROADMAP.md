# Plumeria roadmap

Where the project is and what's deliberately deferred. This consolidates the
"deferred / not yet" notes scattered across `README.md`,
`docs/guide/architecture.md`, and the design specs — it is not a schedule.

Entries are coded for easy reference: **`H.n`** near-term hardening,
**`F.n`** HTTP features, **`P.n`** performance, **`A.n`** the actor track.
Cite them like `H.3`.

## Next, in priority order (2026-10-12)

Ranked by what each does for a real app against what it costs, after a
comparison with http-kit, Jetty, Aleph and `jolt-lang/ring-chez-adapter` (which
already ships WebSocket, gzip, multipart, static files, a reverse proxy and a
failure hook). Details are in each entry below.

1. Small and urgent: `H.15` (done), `F.9` (done), `F.10` (done),
   `F.11` (done), `P.1` a benchmark (done).
2. What other servers ship and plumeria doesn't: `F.12` streamed request bodies
   (done), `F.6` WebSocket (done), `F.13` a Ring adapter entry point
   (done), `F.13b` async handlers (done), `F.14` gzip (done), `F.15` static files with caching and
   ranges (done), `F.16` cookies (done), `F.17` multipart (done).
3. Bigger tracks: `A.1`/`A.2` supervision with `A.3` handler pools (done), `F.7` TLS
   (done; `H.17` dropping root done; `F.19` ACME follows), `F.18` request logging
   and metrics (done).

Not planned: HTTP/2 and HTTP/3. A reverse proxy in front covers them.

## Shipped

- **Non-blocking I/O core** — `plumeria.socket` over Jolt's `jolt.socket`
  (`java.net.Socket`/`ServerSocket` that park a fiber on Jolt's kqueue/epoll
  poller), one `jolt.fibers` fiber per connection. Moved off libuv and the
  branch-only `jolt.fiber` on 2026-10-08; needs jolt >= 0.8.15.
- **HTTP** — `plumeria.{parse,conn,response,json,router,core}`:
  complete-request framing, a **keep-alive HTTP/1.1** server with a
  per-connection **idle timeout** (a read deadline), request size
  limits (400/413/431), a JSON ns (encode + decode), a routes-as-data
  router with path params, and streaming responses via chunked transfer-encoding
  with an `sse` Server-Sent Events helper. Requests and responses are
  Ring-shaped (`F.8`): handlers get `:request-method`, `:uri` and an
  `InputStream` `:body`, and may return a `File`, `InputStream` or seq body.
- **Tooling** — `clojure.test` suite (18 namespaces via `bb test`), a `curl`
  smoke gate, a leak spot-check, and the `bb` task runner. A GitHub Actions
  workflow (`.github/workflows/ci.yml`) runs `bb doctor`, `bb test`, `bb smoke`
  and `bb emfile-check` on Ubuntu (epoll) and macOS (kqueue) with jolt pinned
  to 0.8.23, through `jlt-commons/setup-jolt`. Since 2026-10-12 it runs only
  when started by hand (`gh workflow run ci.yml`), to save runner minutes while
  the repo is private; the automatic PR and `main` triggers come back when it
  goes public.

## Near-term hardening (small, bounded — from the last review)

> **`request-framing-hardening` (`H.1`–`H.4`) shipped 2026-07-24** (pure
> `parse/frame-body`, RFC-7230 §3.3.3); **`H.6` (header-line parsing) shipped
> 2026-07-24; `H.5` (arm→park race, via a jolt.fiber wakeup permit) shipped
> 2026-07-24; `H.7` (field-name `tchar` + bare `CR`/`LF` in the head) shipped
> 2026-07-25; `H.7b` (pure bare-`LF` terminator in `read-head!`) shipped
> 2026-07-26**, unblocked by a recurring-idle-timer retry mitigation for the
> jolt-core/libuv lost-wakeup it exposed (below). All near-term hardening
> (`H.1`–`H.7b`) is now shipped, and `F.2` (streaming) shipped 2026-07-30.
> `H.8`–`H.14` shipped 2026-10-08 and `H.15` on 2026-10-12. The open items
> are ranked under *Next, in priority order* above.
>
> The 2026-10-08 port to `jolt.socket` removed the mechanisms `H.5` and `H.7b`'s
> mitigation relied on (the `jolt.fiber` wakeup permit, the recurring libuv idle
> timer); the hand-written park/wake they protected no longer exists. Their
> entries below describe the code as it was.

- [x] **`H.1` · Persisted 400/413/431 wire test.** (done 2026-07-24 — `framing_test`,
  wire-level via `plumeria.test-client`; also covers `501` + a stalled-body idle-close.)
- [x] **`H.2` · Force-close on a synchronous `tcp/write!` failure.** (done 2026-07-24 —
  `write-resp!` returns `(and (tcp/write! …) @ok?)`; the loop closes on a dead socket.)
- [x] **`H.3` · Robust `Content-Length` parsing.** (done 2026-07-24 — `frame-body`:
  OWS-trim + digit check; invalid/negative → `400`; duplicate `Content-Length` → `400`.)
- [x] **`H.4` · `Transfer-Encoding` request bodies rejected with `501`.** (done 2026-07-24.
  Chunked bodies are decoded since `F.1`; another coding before `chunked` still
  gets `501`.)
- [x] **`H.5` · Close the residual arm→park race in `tcp/read!`.** (done 2026-07-24 —
  jolt.fiber wakeup permit. `tcp/read!`, `fire-interrupt!`, `write!` and `close!`
  wake the parked fiber via `jolt.fiber/unpark`, which records a one-shot permit
  if the fiber hasn't parked yet; the next `park` consumes it, making
  check-and-park atomic against Jolt's preemptive scheduler — no residual window.
  The `resolved?` CAS still does winner-selection. See jolt
  `docs/superpowers/plans/2026-07-24-jolt-fiber-wakeup-permit-h5.md`.)
- [x] **`H.6` · Reject whitespace-before-colon headers (`400`).** (done 2026-07-24 —
  a shared `parse/parse-header-line` splits on the first colon and validates the
  field-name: whitespace-before-colon and empty-name → `400` (a WS-colon
  `Transfer-Encoding` is `400`, not `501`); a no-OWS-after-colon header like
  `Content-Length:5` now parses. Closes the residual TE/CL bypass.)
- [x] **`H.7` · Strict header line-terminator + field-name char validation.**
  (done 2026-07-25 — the two `H.6`-review follow-ons: (a) a **bare `CR`/`LF`
  anywhere in the head** (a bare-LF header smuggled inside a value; RFC 9112 §2.2)
  now → `400` via `parse/bare-eol?` in `frame-body`, closing the mixed-terminator
  smuggling case; (b) **field-names validated as RFC-7230 `1*tchar`**
  (`parse/tchar?`), so form-feed / vertical-tab / NUL / separators in a name → `400`,
  no longer silently dropped. Header **value** char validation stays deferred.)
- [x] **`H.7b` · Recognize a pure bare-`LF` blank-line terminator in `read-head!`**
  (added scope beyond the original `H.7`): so a request with no `CRLFCRLF` at all
  gets a clean `400` instead of the existing timeout/431. (done 2026-07-26 —
  was BLOCKED: its wire test deterministically triggered a confirmed
  jolt-core/libuv lost-wakeup, up to 93%/run under this exact composition.
  Unblocked by a defense-in-depth mitigation, not a root-cause fix: the idle
  timer is now recurring and `tcp/fire-interrupt!` unparks unconditionally on
  every fire instead of only the CAS-winning one, so a lost wakeup gets
  retried instead of hanging the event loop forever. Validated with 250/250
  statistically clean runs against the exact hang-triggering composition
  (well past the 200+-run bar the investigation set). The underlying
  jolt-core/Chez defect itself remains unpinned — see the design notes
  kept outside this repo for the full root-cause
  narrative and the "Two fix directions" this mitigation
  implements. Coverage caveat: the retry only protects `read!`'s park sites
  (every parked read in this server has an idle timer wrapping it); `write!`
  and `close!` park on their own local flag with no recurring-retry coverage,
  so the same underlying race striking one of those paths would not be
  caught by this mitigation.)

- [x] **`H.8` · Parser gaps found against `jolt-lang/ring-chez-adapter` and
  Igropyr.** (done 2026-10-08) The request line must be exactly three tokens
  separated by single spaces, with a token method and an `HTTP/d.d` version
  (`parse/request-line`), else `400`. A well-formed but unsupported version gets
  `505`. A header line with no colon, including an obs-fold continuation, gets
  `400` instead of being dropped. A request now has its own deadline: from its
  first byte, the rest of the head and the body must arrive within
  `:request-ms` (default 30 s) or the client gets `408`; the separate `:idle-ms`
  window (wait for a first byte) still closes silently. A stalled body, which
  used to be closed silently, now gets `408`. Wire tests in `framing_test`
  include a client dripping one byte every 150 ms.
- [x] **`H.9` · No body on `HEAD`, `204` and `304` responses.** (done
  2026-10-08) `render` used to write the body every time, so a `HEAD` response
  with a body desynced a keep-alive connection. A `HEAD` answer now keeps GET's
  headers, `Content-Length` included, with no body, and a streaming handler's
  stream fn never runs for one. A HEAD handler that leaves `:body` empty can
  set `Content-Length` itself and it is kept. The 413 and body-408 rejects
  respect HEAD too. A 1xx, `204` or `304` gets no body and no
  `Content-Length` or `Transfer-Encoding`, whatever the handler set
  (`response/bodyless-status?`). Igropyr's `http.sc` was the reference.
- [x] **`H.10` · Read `Connection` as a token list.** (done 2026-10-08)
  `keep-alive?` compared the whole value, so `Connection: close, TE` read as
  keep-alive. `parse/connection-tokens` splits every Connection line on commas
  and combines repeated lines, so a `close` token anywhere closes and an
  HTTP/1.0 `Keep-Alive, foo` keeps. Igropyr's `connection-has-token?` was the
  reference.
- [x] **`H.11` · Refuse CR/LF in response header names and values**
  (response splitting). (done 2026-10-08) `render` and `render-head` drop a
  handler header whose name isn't a token or whose value holds a control
  character other than HTAB (CR, LF and NUL included), the way Igropyr's
  `header-safe?` does. The drop is silent: there is no logging layer yet.
  Values go through `str` first, and a keyword name is used by its `name`.
- [x] **`H.12` · Write timeout.** (done 2026-10-08) A write to a peer that
  stopped reading parked its fiber forever, because `jolt.socket` writes have
  no timeout. Writes now go out in 64 KB slices, each with a deadline of
  `:write-ms` (30 s, as in Igropyr), and one reaper fiber per server closes a
  socket whose slice runs past it, which wakes the parked write. It bounds a
  write that makes no progress, not a long download: `jolt.socket` copies
  each array into native memory byte by byte (about 4 MB/s, measured
  2026-10-08), so a whole-response deadline would cut off a healthy client
  fetching a large body. Since jolt 0.8.22 (jolt#1318) the copy is one step
  and the throughput note is history; the per-slice deadline stays, since it
  bounds progress, not length. `lifecycle_test` covers a stalled reader and a
  slow reader that keeps reading.
- [x] **`H.13` · Connection cap and graceful shutdown.** (done 2026-10-08)
  Past `:max-connections` (default 1024) open at once, a new connection gets
  `503` and is closed; a client that already sent its request may see a reset
  instead, since the request is never read. The stop fn now drains: it closes
  the listening socket and every idle keep-alive connection, lets in-flight
  requests finish with `Connection: close` for up to `:drain-ms` (default
  10 s, or `(stop! ms)`), closes whatever is left, and answers whether
  everything finished in time. An idle connection that receives its first byte
  just as it's closed loses that request, which HTTP clients retry for
  idempotent methods; so does one whose bytes are still in the kernel buffer,
  unread. A connection accepted while the drain runs is closed at once rather
  than served. Its known gap, an `EMFILE` ending the accept loop, was split
  out as `H.14` and is fixed.
- [x] **`H.14` · Keep accepting after a transient `accept` failure.** (done
  2026-10-08) `socket/accept!` used to answer nil on any failure, and the
  accept loop read nil as "the listening socket closed", so one `EMFILE` (out
  of file descriptors) stopped the server accepting for good while it kept
  serving the connections it had. `accept!` now answers nil only once the
  listener is closed and `:failed` otherwise (jolt doesn't expose the errno),
  and the loop retries a `:failed` after a backoff that doubles from 10 ms to
  1 s and resets on the next connection. The retries aren't reported anywhere
  yet; that waits for an error hook. `bb emfile-check` (also in CI) runs the
  server out of fds under `ulimit -n 64`, frees them, and checks a new
  connection is served; it failed before this fix.
- [x] **`H.15` · Bind loopback by default.** (done 2026-10-12) `http-listen`
  bound `0.0.0.0`, so every server was reachable from the network, whatever the
  caller meant. It now binds `127.0.0.1` unless `:host` names another interface;
  `{:host "0.0.0.0"}` serves every interface as before. ring-chez-adapter made
  the same call for the same reason.
- [x] **`H.16` · Hold the head to `:max-head` even when it arrives whole.**
  (done 2026-10-12) `read-head!` checked the size only while no terminator was
  buffered, so a head that arrived in one fill with its blank line could run
  past `:max-head`. It now checks the terminator's index against the limit
  first, so such a head answers `431` (before any bare-LF terminator check).

## HTTP feature completeness (deferred by the arc's scope)

- [x] **`F.1` · Chunked transfer-encoding.** (done 2026-10-12) The response half
  shipped as `F.2`. Request bodies with `Transfer-Encoding: chunked` used to get
  `501`; they're now decoded whole into `:body`, up to `:max-body` and inside the
  request deadline, with ring-chez-adapter's limits (a 4096-byte size line,
  `(max 16384 (quot max-body 64))` chunks, `max-body + 65536` wire bytes, 8192
  bytes of trailers, framing and routing trailer fields refused). TE with
  Content-Length, on HTTP/1.0, or with `chunked` missing or repeated is `400`;
  another coding before `chunked` is `501`. A chunked request with
  `Expect: 100-continue` gets the `100`. Header values are now trimmed of SP/HTAB
  only, so `chunked<VT>` no longer frames as chunked. The body is read whole
  before the handler runs unless `:stream-body` picks the request (`F.12`).
- [x] **`F.2` · Streaming responses** — (done 2026-07-30 — HTTP/1.1 chunked
  transfer-encoding on the response side. A handler returns
  `{:status 200 :stream (fn [write!] ...)}` instead of `:body`;
  `plumeria.core/write-stream!` writes the header block
  (`Transfer-Encoding: chunked`), drives `write!` (chunk-encoded via
  `plumeria.response/chunk`), then the terminator. Keep-alive is
  preserved — the chunk terminator makes the boundary well-defined regardless
  of whether the client reuses the connection. A mid-stream exception (from
  the handler or a failed write) closes the connection without a terminator
  and without keep-alive; there's no way to retroactively change an
  already-sent status line. `response/sse` is a thin helper on top for
  Server-Sent Events. A peer that stops reading used to park a streaming
  fiber indefinitely; since `H.12` each chunk write has a deadline. It used to
  send `Transfer-Encoding: chunked` to HTTP/1.0 clients too, which RFC 7230
  §3.3.1 forbids; `F.2b` fixed that. Design: kept outside this repo.)
- [x] **`F.2b` · Streaming: HTTP/1.0-safe fallback** — (done 2026-10-08) A
  `:stream` response to a request that isn't HTTP/1.1 gets no
  `Transfer-Encoding` and no `Content-Length`, each `write!` goes out as raw
  bytes, and the connection closes to end the body, even when the client asked
  for keep-alive. A HEAD of a stream or a bodyless-status stream to HTTP/1.0
  closes too. A buffered `:body` response to HTTP/1.0 keeps its
  `Content-Length` and its keep-alive. `response/render-head` takes an
  optional `chunked?`. Limit: a close-delimited body can't signal truncation,
  so a 1.0 client can't tell a stream cut short by a throw from a complete
  one; a 1.1 client still can, from the missing terminator.
- [x] **`F.3` · Keep-alive refinement** — closed 2026-10-08, superseded by `H.8`.
  The worry was a client dribbling a request across many reads to evade a
  per-read idle timer. Since `H.8` the request has its own deadline from its
  first byte (`:request-ms`), and `framing_test` drips one byte every 150 ms to
  check that the client gets `408`.
- [x] **`F.4` · Router: path params** — (done 2026-07-27 — `:name`-style
  colon-prefixed path segments, e.g. `/users/:id`, captured into a new
  `:path-params` request key with keyword keys and raw undecoded string
  values. Exact matches always win over param matches, regardless of route
  declaration order. Wildcard/catch-all routes were left to
  `F.4b`, shipped 2026-10-08. Design: kept outside this
  repo.)
- [x] **`F.4c` · Router: HEAD, 405 and OPTIONS** — (done 2026-10-08) A `HEAD`
  request with no `HEAD` route used to get the router's 404, so `H.9`'s HEAD
  handling never reached a routed app. It now falls back to the `GET` route
  (the handler sees `:request-method :head`). A path with routes for other methods
  answers `405` with an `Allow` header instead of 404, and `OPTIONS` on such a
  path answers `204` with `Allow`; an explicit `HEAD` or `OPTIONS` route wins
  over both, tier by tier: a better-matching `GET` route (exact over param
  over catch-all) still beats an explicit `HEAD` route in a lower tier. New
  helpers: `PATCH`, `HEAD`, `OPTIONS`. `OPTIONS *` stays 404.
- [x] **`F.4b` · Router: wildcard/catch-all routes** — (done 2026-10-08) A final
  `*name` segment captures the rest of the path, one or more segments joined
  by `/` and left undecoded, under `:path-params {:name …}`; it can follow
  literal and `:param` segments (`/u/:id/files/*rest`). Exact routes win over
  param routes, which win over catch-alls, whatever the declaration order.
  `/files`, `/files/` and `/files//etc` don't match `/files/*path` (a capture
  never starts with `/`). A bare `*`, or a `*name` segment that isn't last,
  throws when the router is built; `*` followed by a non-letter (`*.js`)
  stays a literal segment, as before.
- [x] **`F.8` · Ring-shaped requests and responses** — (done 2026-10-08) A
  handler written against the Ring SPEC runs unchanged, stock ring-core
  middleware included. The request map has `:request-method` (a lower-cased
  keyword), `:uri` (raw, no query string), `:query-string`, `:protocol`,
  `:scheme`, `:headers` (repeated lines joined with `","`), `:server-port`,
  `:server-name`, `:remote-addr`, and a `:body` that is always a
  `ByteArrayInputStream` over the raw bytes. This is a clean break: `:method`,
  `:path` and the String `:body` are gone. A response header value may be a
  collection (one line per element), and `:body` may be nil, a String, a
  `byte[]`, a `File` (`Content-Length` from its length, 64 KB slices), an
  `InputStream` or a seq of Strings and `byte[]`s (chunked, or close-delimited
  for HTTP/1.0); the server closes an `InputStream` on every path. The router
  matches the Ring keys and percent-decodes `:path-params` (a bad escape is
  `400`). `ring_compat_test` runs `wrap-params` and `wrap-keyword-params` from
  ring-core 1.15.3 against a real server; ring-core is a test-only dep.
  Caveats: Jolt core has no `java.util.Locale`, so `ring.middleware.cookies` and
  `ring.util.response/file-response` fail to load or run without
  `jolt-lang/time` (see `F.16`); the body is still
  read whole before the handler runs (`:max-body` is unchanged); a `File` is
  read with `FileInputStream` on the connection fiber, a short blocking
  local-disk read. Design: kept outside this repo.
- [x] **`F.5` · JSON decoding** — (done 2026-07-26 — `plumeria.json/decode`,
  a minimal single-pass recursive-descent parser mirroring `encode`'s existing
  style. Objects decode to maps with STRING keys (no keywordize option).
  Not fully RFC 8259-compliant by design: leading zeros in numbers are
  accepted, duplicate object keys resolve last-wins. `\uXXXX` surrogate
  pairs ARE joined into the correct astral codepoint (an unpaired surrogate
  throws), and a number that overflows to Infinity/NaN throws rather than
  producing an unencodable value. Malformed input always
  throws `ex-info`. No request-handling integration — handlers call
  `(json/decode (slurp (:body req)))` themselves, same as `encode`/`response/json`.
  Design: kept outside this repo.)
- [x] **`F.6` · WebSocket upgrade.** (done 2026-11-08) Ring 1.11's
  `:ring.websocket/listener` response, so `ring.websocket` code runs
  unchanged; the socket satisfies `Socket` and `AsyncSocket`. New
  `plumeria.websocket`: a Clojure SHA-1 (Jolt has no MessageDigest), the
  RFC 6455 codec and limits adapted from ring-chez-adapter, a frame loop on
  the connection fiber with ping-based idle detection, one lock per socket
  and an ordered async queue. `ring/ring-websocket-protocols` is plumeria's
  first runtime dependency. Stop sends 1001; a TLS connection gained a
  write-order lock so records from several senders stay in order.
- [x] **`F.7` · TLS (`https://`).** (done 2026-11-06) `:tls {:certs [{:cert
  :key} ...] :reload-ms :handshake-ms}` on `run-server`/`http-listen`. A new
  `plumeria.tls` drives OpenSSL 3 over memory BIOs, so the ciphertext moves
  through `plumeria.socket` and every wait parks the fiber; a `TlsConn` behind
  the new `socket/Transport` protocol keeps conn, parse and response unaware of
  TLS. One certificate per domain: the first TLS record is read in Clojure, its
  SNI name parsed, and the first pair whose certificate covers it is used (an
  OpenSSL servername callback was the first design, but jolt can preempt a fiber
  inside a foreign callback and abandon OpenSSL's C frames: 18 of 200 handshakes
  at a tight quantum). Changed files reload without a restart, a bad renewal
  keeps the old pair, and replaced contexts are freed after `:handshake-ms`.
  TLS-layer writes stamp the connection's `:write-ms` deadline. `:redirect-http`
  adds a plain listener answering 301, and `plumeria.https/wrap-hsts` the HSTS
  header. OpenSSL's atexit cleanup is skipped (it raced exiting threads, about 5
  exits in 18 of the tests). Keep-alive over TLS ran at 0.76-0.85 of plaintext
  on loopback; new connections: see `P.4` (ab's 299/s was ab's limit). jolt upstream: a fiber
  should not be preempted inside a foreign callback (not filed yet).
- [ ] **`F.19` · Automatic certificates (ACME).** Obtain and renew Let's Encrypt
  certificates in-process (HTTP-01 on the `:redirect-http` listener), feeding
  `F.7`'s registry, which already swaps pairs at runtime.
- [x] **`H.17` · Drop root after binding.** (done 2026-11-07) `:run-as {:user
  :group}` on `run-server`/`http-listen`: every listener binds as root, then
  `plumeria.privileges` calls libc's `initgroups`, `setgid` and `setuid` (never
  raw syscalls, so glibc changes every thread), checks the ids, that no group 0
  is left and that `setuid(0)`/`setgid(0)` fail, and on Linux reads every
  thread's ids under `/proc/self/task`; only then do the accept loops start. A
  failure closes the listeners and throws; uid/gid 0 targets are refused. With
  group-readable keys reload goes on working; otherwise `tls/after-drop!` turns
  it off with one `:tls-reload-disabled` event. `bb drop-check` (as root) is
  the real gate; `bb test` covers everything around the switch. The systemd
  alternative (`CAP_NET_BIND_SERVICE`) is in the README.
- [x] **`P.4` · TLS handshake cost.** (done 2026-11-10, no code change) ab at
  c=10 got 299 new HTTPS connections a second (p50 31 ms), and that was ab's
  limit. Timing `tls/handshake!`'s phases: `SSL_do_handshake` about 0.11 ms a
  call (two per handshake); at c=1 the long wait (2.1 ms p50) is the read after
  the server's flight, i.e. ab's turn; at c=10 every read waits 5 to 8 ms, ten
  connections queueing in one client. Ten parallel `openssl s_time -new`
  clients got 2,883 to 4,319/s against ab's 275 to 393 on the same server, at
  about 0.86 ms of server CPU per connection (~2.5 of 10 cores at 2,931/s).
  `TLS=1 bb bench` now ends with that s_time cell. The allocation and Nagle
  probes weren't needed.
- [x] **`F.9` · `Expect: 100-continue`.** (done 2026-10-12) A client that sends
  it holds its body until the server answers `100 Continue`; curl sends it on
  large POSTs and waits 1 s before giving up, so a 2 MB curl POST took 1.11 s.
  The server now writes the `100` just before reading the body (0.07 s), for
  HTTP/1.1 only, and not when the body is over `:max-body`, which gets its `413`
  with no `100` first. Other expectations are ignored rather than answered
  `417`.
- [x] **`F.10` · `:on-error` hook.** (done 2026-10-12) A handler that threw got
  a bare `500` and nothing was reported; neither were `H.14`'s accept retries,
  `H.11`'s dropped response headers, or `H.12`'s reaper closes. `http-listen`
  now takes `:on-error`, a fn of one event map, called for `:handler-threw`,
  `:render-failed`, `:stream-threw`, `:file-failed`, `:header-dropped` (name
  only), `:write-timeout`, `:accept-failed` and `:connection-threw`. The default
  prints one line to stderr. Client-caused rejects and closed peers stay
  unreported; they belong in `F.18`'s request log.
- [x] **`F.11` · Proxy headers.** (done 2026-10-12) `:trusted-proxies` takes
  addresses and CIDR ranges (IPv4 and IPv6, parsed by hand in `plumeria.proxy`
  since only `plumeria.socket` touches java.net). From a trusted peer,
  `Forwarded` (or failing that `X-Forwarded-For`/`-Proto`/`-Host`/`-Port`)
  sets `:remote-addr` (the rightmost untrusted hop), `:scheme`, `:server-name`
  and `:server-port`. Every trusted proxy must set or strip `Forwarded`, since
  it wins over `X-Forwarded-*`.
- [x] **`F.12` · Stream request bodies.** (done 2026-10-12) `:stream-body`
  (`true`, or a predicate on the request without `:body`) picks requests whose
  `:body` is an `InputStream` reading from the socket as the handler goes, for
  Content-Length and chunked bodies (one step-wise decoder serves both the
  buffered and the streamed chunked path). Its own limits: `:max-stream-body`
  (default 1 GiB, `413`) and `:body-read-ms` (default 30 s per read, `408`);
  no total deadline. The `100 Continue` goes out on the handler's first read. A
  failed read throws `IOException`, and an escaping one answers the buffered
  path's status and closes. An unread leftover is drained up to 64 KB before
  the response, else the connection closes. `bb smoke` streams 200 MB both ways
  (about 5.6 s each, RSS +11 MB, measured 2026-10-12).
- [x] **`F.13` · Ring adapter entry point.** (sync half done 2026-11-04)
  `run-server handler opts` in the shape Ring adapters use: `opts` is
  `http-listen`'s map plus `:port` (default 3000; 0 takes any free port), and
  it answers a handle `{:port :host :stop}` whose `:port` is the port actually
  bound. `stop-server handle [drain-ms]` drains and stops, answering true when
  every connection finished in time; a further stop once everything has
  finished answers true at once. `http-listen` is unchanged: both are faces of
  one private `start-server!`. The async form is `F.13b`.
- [x] **`F.13b` · Async handlers.** (done 2026-11-08) `:async? true` calls
  Ring's `(handler req respond raise)`; the connection parks on a promise for
  the first answer, up to `:async-timeout-ms` (30 s, then 503 and
  `:async-timeout`). Later answers are accounted for (bodies closed, errors
  reported). plumeria's router and middleware take both arities.
- [x] **`F.14` · gzip.** (done 2026-11-04) `plumeria.gzip/wrap-gzip`, Ring
  middleware over Jolt's `java.util.zip.GZIPOutputStream`. It compresses every
  body kind but `File` and keeps each one's kind: bytes stay length-framed
  (compressed in 64 KB slices, so one zlib call never holds the carrier long),
  an `InputStream` or a seq becomes a compressing `InputStream`, and a
  `:stream` fn is wrapped with a sync flush per write, so SSE events aren't
  held back. `Vary: Accept-Encoding`, an `ETag` with `-gz`, the `-gz`
  stripped from `If-None-Match`/`If-Match` before the handler, and a `304`
  for a `-gz` tag given the `-gz` back. Options `{:min-size :compressible?
  :compress?}`, the last being the BREACH opt-out. Every compressor is ended
  on every path, since an unclosed one leaks about 70 KB of native memory on
  Jolt (5000 left open: RSS +350 MB). `File` bodies are left alone; `F.15`'s `wrap-static` keeps its own gzip copies.
  Benchmarked 2026-11-05 (`GZIP=1 bb bench`, a 12.8 KB JSON page over
  loopback, keep-alive c=10): 27.3k req/s bare, 22.7k through `wrap-gzip`
  for a client that doesn't accept gzip, 19.2k compressed to 1.3 KB. Of the
  decline path's 24.5 us per call, 21 us is encoding a String body to UTF-8
  only to compare its length with `:min-size`. Fixed the same day: the
  length is now measured without encoding (`utf8-at-least?`), and the decline
  path takes 2.6 us. A quiet re-run put declined at 0.87 to 1.13 of bare
  throughput, against 0.81 to 0.83 before.
- [x] **`F.15` · Static files.** (done 2026-11-06) `plumeria.static/wrap-static`
  serves a directory with nothing in front: safe paths (each segment decoded
  on its own; `..`, encoded `/` or `\`, NUL, dotfiles but `/.well-known/`,
  symlinks refused and passed to the handler like a miss), mime types, index
  files and a 301 for a directory without its slash, `:cache-control` as a
  String or a fn, an optional `:spa-fallback` (after the handler's 404, for
  HTML navigations to a path with no dot), and an in-memory cache of files up
  to 1 MiB with gzipped copies of text. `plumeria.files` gives ETag (size +
  mtime), Last-Modified, 304, single-range 206, 416 and If-Range, also as
  `wrap-file-conditions` for a handler's own `File`. Core gained a
  `response/file-range` body and reads every File body on a per-server disk
  pool (`:file-threads`), which narrows invariant 1's exception to metadata.
  Benchmarked (`STATIC=1`): with the default pool a cached asset at 22-27k req/s
  and its 304 at 25-28k, against 26-33k bare; 20 concurrent 64 MiB downloads over loopback leave `/plaintext`
  at about a tenth of its throughput (about half with `:file-threads 2`, for
  11-16% slower downloads), so capping concurrent transfers is a possible
  follow-up. Nothing bypasses the connection's writer, so `F.7` (TLS) wraps
  it unchanged.
- [x] **`F.16` · Cookies.** (done 2026-11-04) `ring.middleware.cookies` and
  `ring.middleware.session` need `java.util.Locale`, which Jolt core lacks and
  `jolt-lang/time` provides (RFC 0014 `:jolt/provides`). It is a documented
  dependency for users, in plumeria's `:test` alias only, and no library code
  changed. `ring_compat_test` pins it over a real server: a `Cookie` header
  parsed into `:cookies`; two `Set-Cookie` lines with `Max-Age`, `Path`,
  `HttpOnly`, a `ZonedDateTime` `:expires` and a value with `=` and a space
  that ring encodes as `a%3Db+c`; two client `Cookie` lines (joined with
  `,` by plumeria) giving two cookies; and a memory-store session over two
  connections. A `java.util.Date` `:expires` fails on the JVM too, since ring
  1.15 extends its date protocol to `ZonedDateTime` only.
- [x] **`F.17` · Multipart form uploads.** (done 2026-11-08)
  `plumeria.multipart/wrap-multipart-params`, Ring's request shape and options
  over `jolt-lang/multipart`'s incremental parser (an opt-in dependency the
  app adds),
  spooling files to temp files as they arrive. RFC 2046 boundaries only (a
  long one made the parser's search cost ~27 s per 512 KiB), limits on files,
  fields and parts, both arities. Upstream: the parser's boundary search was
  naive (~1.1 s per MiB at a 70-char adversarial boundary), filed as
  jolt-lang/multipart#2 and fixed in #3 (linear, 28 ms per MiB), released
  as v0.1.2; the `:test` pin moved to it and the README's upload caveat
  went (2026-11-09).
- [x] **`F.18` · Request logging and metrics.** (done 2026-11-08)
  `:access-log` (one entry per response written, core's rejects included,
  read off the connection's `send!`), `plumeria.log` (NCSA combined lines,
  Apache escaping, one writer agent) and `server-stats` (open connections and
  websockets, responses by class). No exporter or histograms.

## Performance

- [x] **`P.1` · Benchmark.** (done 2026-11-04) `bb bench` runs
  ring-chez-adapter's `ab` matrix (plain and keep-alive, c=10 and c=100,
  `/plaintext` and `/json`, TIME_WAIT settle, a raw-socket drop probe on a
  failed cell) against minimal Undertow and Jetty references in
  `benchmark/`, and against ring-chez itself with `RCA=<checkout>`;
  `BIG=1` adds 32 MB GET and POST cells. First findings (M-series Mac, jolt
  0.8.23 nightly, `-n 10000`): `plain` is the connect cost and every server
  lands at about 3k req/s; on keep-alive plumeria does 22.7k at c=10 and
  18.2k at c=100 against 55-63k for the JVM references, 43.6k for ring-chez
  `:threads` and 17.7k for ring-chez `:fibers`. Full table and reading in
  `benchmark/README.md`, with a caveat that this host's plain and JVM
  keep-alive figures sit well under ring-chez's published same-class numbers,
  so only rows from one run compare. The BIG cells track the 32 MB GET
  (0.03 s since jolt 0.8.22's one-step socket writes, 8.73 s before), the
  streamed POST (F.12) and the buffered POST (P.2) separately. The ports are
  fixed (8080-8083) so the cells match ring-chez's; the runner refuses a port
  that already has a listener and kills only the listeners it started.
- [ ] **`P.5` · Keep-alive: plumeria's own request path.** (2026-11-11) On jolt
  v0.8.26, rotated rounds at load 8-15: plumeria 19-26k / 20-28k req/s
  (c=10 / c=100), ring-chez-adapter v0.9.1 `:threads` 49-76k at c=10, and
  ring-chez `:fibers` with `:handler-on-fiber` (plumeria's shape) 13-40k /
  26-28k. Fewer carriers didn't help plumeria (4 carriers 22-23k, 2 carriers
  13k), unlike ring-chez's `:fibers`. This item first blamed waking a fiber
  per request; measuring server CPU per request refuted that. A bare
  `jolt.socket` loop costs 67-70 us with a fiber per connection and 62-86 us
  with a thread, ring-chez `:threads` 61-67 us, plumeria 167-173 us. The
  extra is user time in plumeria's own steps, at c=1 as well (139-149 us
  against 45-48 us), so it isn't carrier contention. Allocation is part of
  it: 38 KB per request against the bare loop's 11 KB, the collector at
  9-19% of the time against under 1%. First cuts (2026-11-11): `analyze`
  walks the head once by index (9.1 -> 3.2 KB, 14 -> 6 us), the port and
  peer are read once per connection, `server-name` without a regex,
  `read!` asks `available()` only after a full read, and `head-terminator`
  is hinted and gated (5.2 -> 1.0 us). Together: 38 -> 28.5 KB per request,
  and in rotated rounds at load 11-15, CPU per request 171-197 -> 136-158 us
  at c=10 (23-28k -> 31-36k req/s) and 139-149 -> 107-112 us at c=1. Left,
  timed in the server with thread CPU time: `analyze` 13 us, `render-bytes`
  plus `dropped-headers` (two walks of the same headers) 12 us,
  `read-head!`'s copies about 8 us, the meter and deadline writer about
  7 us, `flush-log!`'s shared stats atoms 4 us. jolt's own socket read and
  write take about 37 us of it, which the bare loop pays too. A jolt trap
  found on the way: `==` allocates (15 KB per 115-byte scan), and `^:const`
  values aren't folded into `=`.
- [x] **`P.3` · The keep-alive request path.** (first pass done 2026-11-04)
  The `P.1` benchmark put plumeria at 22.7k / 18.2k req/s on keep-alive
  against a bare `jolt.socket` + fibers loop at 42-50k on the same host, so
  the runtime was not the limit. Measured causes and fixes: the parser's
  regex and char-seq helpers became index loops, and the head is parsed once
  (`parse/analyze`, which core calls in place of three re-parses); the
  renderer builds the head in one `StringBuilder` with a loop header check;
  and `socket/read!` reads through one buffer per connection, sized by what
  has arrived, because jolt's `InputStream.read` allocates the requested
  length per call (64 KB of heap per request before: 2.2 GB and 282 ms of
  collection per 20k requests, 0.9 GB and 167 ms after). `bb bench-micro`:
  parse-head + frame-body + connection-tokens 39 -> 11.6 us (as `analyze`),
  render-bytes + dropped-headers 7.6 -> 4.5 us. Back to back on a quiet
  host: `main` 17.8-20.1k (c=10) and 20.2-20.8k (c=100), this pass
  24.8-27.6k and 25.5-26.3k, p99 at c=100 29-36 ms -> 18-21 ms. Short of the
  35k estimate. Next, in measured order: jolt's per-call recv overhead
  (jolt-lang/jolt#1500, fix in #1503: 72 -> 8 KB per small read, and a
  32 MB POST 0.91 s -> 0.025 s, since each 64 KB read was copied out one
  element at a time; keep-alive unchanged) and the remaining `str/split`s
  in `analyze`. The `:max-requests` default went 100 -> 1000 (nginx's
  `keepalive_requests`): 6 reconnects in 10000 requests instead of 96. The
  re-run matrix (`benchmark/README.md`) has plumeria at 28.3k / 29.2k on
  keep-alive against 68-71k for the JVM references on that run, and
  31.8k / 29.1k against 58-70k on 2026-11-05.

## Code quality

- [x] **`Q.1` · core.clj split by the metrics report.** (done 2026-11-09)
  `bb metrics` (jolt-metrics v0.2.2) put `src/plumeria/core.clj` at the top
  of its queue: risk 1.0, 653 source lines, ten queued functions, with
  `serve-connection` at CC 35, cognitive 115, nesting 9 over 108 lines.
  First the ten were flattened in place: one request became named steps
  (read the head, streamed or buffered, read the body, run the handler,
  answer), each answering a value or a rejection, which is data written in
  one place; the writers took an option map; the file transfer, the async
  path, the drain, the accept loop and the stop got named steps. Then the
  namespace split into `plumeria.write` (163 source lines),
  `plumeria.connection` (357) and `plumeria.server` (263), with
  `plumeria.core` (37) left as the public API, unchanged. None of the four
  has a critical finding; three warnings are left on purpose
  (`write-resp!`'s fifth parameter, `pump!` and `deadline-writer`'s
  nesting). Nothing a user can see changed: `reject_test` pins every
  rejection's wire bytes and the connection's cleanup on an `Error`, added
  before any code moved. `ab -k` `/plaintext`, six interleaved rounds against
  `main` on jolt v0.8.24: 0.98 / 1.00 of `main`'s median (c=10 / c=100)
  after the flattening, 1.04 / 1.09 after the split, inside the host's
  round-to-round spread either way.

## Bigger track — the actor kernel (Layer B)

The HTTP server is a plain fiber-per-connection with **no supervisor**. The
Igropyr-era design for this (`jolt.fiber` actor kernel) is stranded with that
branch. `jlt-commons/ensemble` now provides Erlang/OTP-style processes,
`gen_server` and supervisors (including `:simple-one-for-one`) on `jolt.fibers`,
and is the likely foundation. It needed `jolt.fibers/kill!`, which jolt 0.8.20
added, so the track is unblocked.

- [ ] **`A.1` · Actor kernel** — gen-server, mailboxes, links / monitors.
- [ ] **`A.2` · Supervised worker pool** for the HTTP server (fault tolerance) — depends
  on `A.1`. This is what would make the server production-grade under handler crashes.
- [x] **`A.3` · Handler pools.** (done 2026-11-10) `:handler-pool` takes a
  `jolt.fibers` pool or `{:pool p | :size n :when pred}`, checked before
  anything binds. A picked request's handler runs on the pool and the
  connection fiber parks until it answers. Its response body (a `:stream`
  fn, an `InputStream`, a lazy seq) and a `:stream-body` request body run
  there too, and so does an async handler. Unpicked requests stay inline. A
  `:size` pool belongs to the server and is shut down by the stop fn; a
  passed pool outlives it. On one carrier a handler pinned in `usleep` for
  1.5 s held a second request for over a second without the pool and under
  500 ms with it (`handler_pool_stall_test`). A probe found what the pool
  can't fix: a C call bound without `{:blocking true}` makes Chez's collector
  wait for it, so an allocating thread anywhere waited 1.44 s behind it (40 ms
  with `:blocking`); the README says so. `ab -k` `/plaintext`, six rotated
  rounds against `main` on jolt v0.8.25: off 1.02 / 1.16 (c=10 / c=100), within
  noise, and every request on the pool 0.81 / 0.94, about 8 µs per picked
  request. `File` bodies stay on the disk pool (`:file-threads`), so invariant
  1's metadata exception stands.

## Sources

- Arc plans and design notes are kept outside this repository.
