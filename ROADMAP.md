# Roadmap

What's next, and an index of what's done. Items carry an id (`H.n`
hardening, `F.n` HTTP features, `P.n` performance, `Q.n` code quality, `A.n`
the actor track) because code comments and commit messages cite them.

## Open

- **`P.5` Keep-alive request cost.** plumeria spends about twice the CPU per
  keep-alive request that a bare `jolt.socket` loop does, and the extra is in
  its own request path, not in fibers or carrier contention. The first cuts
  took it from 139-197 µs to 107-158 µs of server CPU per request, depending on concurrency. What's left is spread
  over parsing, rendering, the access-log meter and the deadline writer, plus
  jolt's own socket read and write, which the bare loop pays too.
- **`F.19` Automatic certificates (ACME).** Obtain and renew Let's Encrypt
  certificates in-process (HTTP-01 on the `:redirect-http` listener), feeding
  the certificate registry, which already swaps pairs at runtime.
- **`A.1` Actor kernel.** Processes, mailboxes, links and monitors, likely
  on [jlt-commons/ensemble](https://github.com/jlt-commons/ensemble), which
  provides OTP-style `gen_server` and supervisors on `jolt.fibers`.
- **`A.2` Supervised worker pool**, built on `A.1`, so a handler that crashes
  is restarted. Handler pools (`A.3`) already keep a blocking handler off the
  connection fibers, but nothing supervises them.

Not planned: HTTP/2 and HTTP/3. A reverse proxy in front covers them.

## Done

| id | | id | |
|---|---|---|---|
| `H.1` | 400/413/431 wire tests | `F.1` | chunked request bodies |
| `H.2` | close on a failed write | `F.2` | streaming responses |
| `H.3` | strict `Content-Length` | `F.2b` | close-delimited streaming for HTTP/1.0 |
| `H.4` | `Transfer-Encoding` rules | `F.3` | keep-alive refinement (folded into `H.8`) |
| `H.5` | a read race of the libuv era | `F.4` | router path params |
| `H.6` | whitespace before a header colon is `400` | `F.4b` | router catch-all routes |
| `H.7` | strict line terminators and field names | `F.4c` | router HEAD, 405 and OPTIONS |
| `H.7b` | a bare-LF head terminator | `F.5` | JSON decoding |
| `H.8` | parser gaps against ring-chez-adapter and Igropyr | `F.6` | WebSocket |
| `H.9` | no body on HEAD, 204 and 304 | `F.7` | HTTPS |
| `H.10` | `Connection` as a token list | `F.8` | Ring-shaped requests and responses |
| `H.11` | unsafe response headers dropped | `F.9` | `Expect: 100-continue` |
| `H.12` | write timeout | `F.10` | `:on-error` hook |
| `H.13` | connection cap and graceful stop | `F.11` | proxy headers |
| `H.14` | keep accepting after EMFILE | `F.12` | streamed request bodies |
| `H.15` | bind 127.0.0.1 by default | `F.13` | `run-server`, the Ring adapter entry point |
| `H.16` | `:max-head` for a head that arrives whole | `F.13b` | async handlers |
| `H.17` | drop root after binding | `F.14` | gzip |
| `P.1` | the benchmark | `F.15` | static files |
| `P.2` | body reads filled in place | `F.16` | cookies and sessions |
| `P.3` | keep-alive request path, first pass | `F.17` | multipart uploads |
| `P.4` | TLS handshake cost (no change needed) | `F.18` | access log and stats |
| `Q.1` | `core.clj` split into server, connection and write | `A.3` | handler pools |
