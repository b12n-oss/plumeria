<p align="center"><img src="docs/images/logo.svg" alt="Plumeria logo: a five-petalled plumeria flower, cream with pink edges and a yellow centre" width="160"></p>

<h1 align="center">Plumeria</h1>

A keep-alive HTTP/1.1 server with one [Jolt](https://github.com/jolt-lang/jolt)
fiber per connection. Each connection runs on a lightweight fiber and uses
ordinary blocking-style socket calls, but the socket underneath is non-blocking:
when a read or write would block, Jolt parks the fiber on its kqueue/epoll
poller and resumes it once the socket is ready. So there's no OS thread per
connection and nothing blocks a carrier thread.

It started out on libuv through a branch build of Jolt. Since October 2026 it
runs on the sockets and fibers that Jolt itself ships.

Written in **Clojure on the Jolt runtime (Chez Scheme)**, not the JVM.

**Status: early and in active development.** It serves keep-alive HTTP/1.1
with routing, streaming, SSE, chunked bodies, Ring-shaped requests and
responses, async handlers, WebSocket, multipart uploads, gzip, static files
and HTTPS, and it can drop root after binding.
There are no releases yet, and options, defaults and namespaces may still
change between commits (binding `127.0.0.1` by default was one such change),
so pin a commit if you depend on it. Most of the testing has been on macOS.
[`ROADMAP.md`](ROADMAP.md) lists what's next and what's deliberately left out.
Feedback is welcome, whether that's a bug, a rough edge or a use case it
doesn't cover yet: open an issue.

```clojure
(require '[plumeria.core :as http])

(def server
  (http/run-server
    (fn [req]
      {:status 200
       :headers {"Content-Type" "text/plain"}
       :body (str "you asked for " (:uri req) "\n")})
    {:port 18090}))
;; $ curl http://127.0.0.1:18090/hi   ->   you asked for /hi
;; The Ring adapter shape: run-server returns at once with a handle whose
;; :port is the port actually bound ({:port 0} takes any free one), and
;; (http/stop-server server) stops accepting, lets in-flight requests finish,
;; closes idle connections, and returns once they are all gone.
;; It binds 127.0.0.1 only; {:port 18090 :host "0.0.0.0"} serves other machines.

;; The same server with the port as an argument and a bare stop fn:
(def stop! (http/http-listen 18090 (fn [req] {:status 200 :body "hi\n"})))
;; (stop!) drains and stops, as (http/stop-server server) does above.
```

## Requirements

- **Jolt 0.8.15 or newer**, for `jolt.socket`, `jolt.fibers` and read timeouts on
  a fiber. Tested on 0.8.26. Plain HTTP needs nothing else: no libuv, no native
  libraries.
- **OpenSSL 3**, only for HTTPS (`:tls`). On macOS that's Homebrew's `openssl@3`
  (`/opt/homebrew/opt/openssl@3/lib` or `/usr/local/opt/openssl@3/lib`), never the
  system LibreSSL in `/usr/lib`. On Linux it's `libssl.so.3`. Set
  `JOLT_OPENSSL_LIBDIR` to point somewhere else. A server without `:tls` never
  loads it.
- **`ring/ring-websocket-protocols`**, a git dependency in `deps.edn`: one
  file of Ring 1.11's websocket protocols, so a handler written for
  `ring.websocket` runs unchanged. It loads only on the first upgrade.
- **`jolt-lang/multipart`**, only for `plumeria.multipart` (F.17): add it to
  your app's `deps.edn` (Apache-2.0, the RFC 7578 parser), so a server that
  takes no uploads downloads nothing extra:
  `jolt-lang/multipart {:git/url "https://github.com/jolt-lang/multipart" :git/tag "v0.1.2" :git/sha "2e34a9ed96af5d7077874bd9ccfde831ed10de9a"}`.

## Layers

```mermaid
flowchart TD
    socket["plumeria.socket<br/>listen! / accept! / read! / write! / close! over jolt.socket"]
    conn["plumeria.conn<br/>per-connection buffered reader (complete-request framing)"]
    parse["plumeria.parse<br/>pure request-head parser (request line + headers + body framing)"]
    proxy["plumeria.proxy<br/>:trusted-proxies, Forwarded / X-Forwarded-*"]
    json["plumeria.json<br/>minimal JSON encode/decode"]
    response["plumeria.response<br/>pure HTTP/1.1 response renderer (+ json helper)"]
    router["plumeria.router<br/>routes-as-data dispatch + path params + *catch-all, 404/405 on miss"]
    gzip["plumeria.gzip<br/>wrap-gzip: Ring middleware, gzip for buffered and streamed bodies"]
    files["plumeria.files<br/>304 / 206 / 416 for File bodies (wrap-file-conditions)"]
    static["plumeria.static<br/>wrap-static: serve a directory, cache, SPA fallback"]
    tls["plumeria.tls<br/>:tls: OpenSSL 3 over memory BIOs, SNI, certificate reload"]
    https["plumeria.https<br/>redirect-handler (:redirect-http), wrap-hsts"]
    websocket["plumeria.websocket<br/>RFC 6455 for Ring 1.11 listeners (F.6)"]
    multipart["plumeria.multipart<br/>wrap-multipart-params over jolt-lang/multipart (F.17)"]
    core["plumeria.core<br/>http-listen / run-server, the public API over plumeria.server (bind, accept loop, stop),<br/>plumeria.connection (a fiber per connection, keep-alive loop, idle window, request deadline, size limits)<br/>and plumeria.write (responses, files on the disk pool)"]

    socket --> conn --> core
    parse --> core
    parse --> proxy --> core
    json --> response --> core
    router -.->|handler| core
    response --> gzip -.->|wraps the handler| core
    response --> files --> static -.->|wraps the handler| core
    socket --> tls -.->|loaded only with :tls| core
    conn --> websocket -.->|loaded on the first upgrade| core
    multipart -.->|wraps the handler| core
    https --> core
```

Called on a fiber, `accept!`, `read!` and `write!` park that fiber until the
socket is ready, so a handler reads like blocking code but never holds a carrier
thread. Each read waits only for the time left on the connection's clock: the
idle window while waiting for a request, then a deadline running from the
request's first byte (see the hardening notes below).

**Streaming responses** — HTTP/1.1 chunked transfer-encoding on the response side.
A handler returns `{:status 200 :stream (fn [write!] ...)}` instead of `:body`;
`plumeria.write`'s stream writer writes the chunked-transfer-encoded header block, drives
`write!` (chunk-encoded via `response/chunk`), then the terminator. Keep-alive
is preserved. An HTTP/1.0 client has no chunked coding, so it gets the raw
bytes with `Connection: close`, and the body ends when the connection closes.
A thin `response/sse` Server-Sent Events helper is available on top.

## Requests and responses

Handlers speak [Ring](https://github.com/ring-clojure/ring/blob/master/SPEC.md).
The request map has these keys:

| key | value |
|---|---|
| `:request-method` | lower-cased keyword: `:get`, `:post`, `:purge` |
| `:uri` | the target up to the first `?`, raw (not percent-decoded); an absolute-form target is reduced to its path |
| `:query-string` | the text after the first `?`, or `nil` without one |
| `:protocol` | `"HTTP/1.1"` or `"HTTP/1.0"` |
| `:scheme` | `:http` |
| `:headers` | `{lower-cased-name value}`; repeated header lines are joined with `","` (Cookie included, as ring-jetty does) |
| `:server-port`, `:server-name`, `:remote-addr` | from the accepted socket and the `Host` header (`"localhost"` without one); from proxy headers when the peer is in `:trusted-proxies` (below) |
| `:body` | a `java.io.ByteArrayInputStream` over the raw bytes, empty when there is no body; for a request `:stream-body` picks, an `InputStream` that reads from the socket (below) |

So a handler reads a JSON body with `(json/decode (slurp (:body req)))`.
`plumeria.router` adds `:path-params`, percent-decoded as UTF-8 (a bad escape
answers `400`). Plumeria doesn't parse query strings or forms; ring-core's
middleware does (below).

**Behind a proxy.** Plumeria can serve HTTPS itself (see HTTPS below), but when
a reverse proxy terminates TLS instead, every request looks like it came from the
proxy over plain HTTP. Name the proxy's addresses and the
server reads what it says about the client:

```clojure
(http/http-listen 8080 handler {:trusted-proxies ["127.0.0.1" "10.0.0.0/8"]})
```

`:trusted-proxies` takes IPv4 and IPv6 addresses and CIDR ranges; a bad entry
throws before the server binds. For a request whose peer is one of them,
`:remote-addr`, `:scheme`, `:server-name` and `:server-port` come from its
`Forwarded` header (RFC 7239) when it has one, else from `X-Forwarded-For`,
`-Proto`, `-Host` and `-Port`. The client address is the rightmost entry in the
chain that isn't a trusted proxy, so a client can't pose as another address by
starting the chain itself. The scheme, host and port come from the value the
nearest proxy wrote, and the port falls back to 443 or 80 by the forwarded
scheme. A request from any other peer is left alone whatever headers it sends,
and the headers stay in `:headers` either way.

Because `Forwarded` wins when present, every trusted proxy must set or strip
it. A proxy that only appends `X-Forwarded-For` and passes a client's own
`Forwarded` header through lets that client choose its address.

A response is `{:status :headers :body}`. A header value may be a collection,
which goes out as one line per element (`"Set-Cookie" ["a=1" "b=2"]`). The
`:body` decides the framing:

| `:body` | sent as |
|---|---|
| `nil`, a String, a `byte[]` | `Content-Length` (Strings as UTF-8) |
| `java.io.File` | `Content-Length` from `.length`, streamed in 64 KB slices; a file that can't be opened answers `500` |
| `java.io.InputStream` | chunked (HTTP/1.1) or close-delimited (HTTP/1.0), read in 64 KB slices |
| a seq, list or vector of Strings and `byte[]`s | chunked or close-delimited, one chunk per element |
| anything else | `Content-Length`, via `str` |

The server closes an `InputStream` body on every path, including `HEAD`, `204`
and a failed write. The `:stream` extension described above still works.

### Ring middleware on Jolt

ring-core 1.15.3 runs on Jolt. `wrap-params` and `wrap-keyword-params` are
tested against a real server in `ring_compat_test`. Plumeria itself doesn't
depend on ring-core; add it to your own `deps.edn`:

```clojure
{:deps {ring/ring-core  {:git/url "https://github.com/ring-clojure/ring"
                         :git/sha "fd08dd8d905bc8062866cfec938c8cbf65afc7b0"
                         :deps/root "ring-core"}
        ring/ring-codec {:git/url "https://github.com/ring-clojure/ring-codec"
                         :git/sha "1b2bdf11bcd057720141124e5f33c6f3e2a46790"}}}
```

**Cookies and sessions.** `ring.middleware.cookies` and
`ring.middleware.session` need `java.util.Locale`, which Jolt core doesn't
have. [jolt-lang/time](https://github.com/jolt-lang/time) provides one, so add
it next to ring-core:

```clojure
io.github.jolt-lang/time {:git/url "https://github.com/jolt-lang/time.git"
                          :git/sha "b6d64a9ea4a71c6d40f66d0c3c9c4fff28f1bf8c"}
```

With it, both work against a real server (`ring_compat_test`): `:cookies` is
parsed from the request, each response cookie goes out as its own `Set-Cookie`
line, `:expires` takes a `java.time.ZonedDateTime` (ring 1.15 doesn't take a
`java.util.Date`, on the JVM either) and `:max-age` an int or a `Duration`,
and the default memory session store keeps a session across connections. A
client that sends several `Cookie` lines gets them joined with `","`, which
ring's parser splits back into separate cookies.

`ring.util.response` loads without it, but `file-response` needs
`java.util.Locale` when called (for its `Last-Modified` date). With
jolt-lang/time it answers `200` with `Last-Modified`, checked by hand and not
tested here. Returning a `java.io.File` as the `:body` needs nothing extra.

### Compression

`plumeria.gzip/wrap-gzip` is Ring middleware that gzips a response when the
client accepts it. Wrap the handler, or one route, and pass an options map if
the defaults don't fit:

```clojure
(require '[plumeria.gzip :as gzip])

(gzip/wrap-gzip handler)
(gzip/wrap-gzip handler {:min-size 1024                     ; bytes, for a String or byte[] body
                         :compressible? gzip/compressible?  ; a fn of the Content-Type
                         :compress? (fn [req resp] true)})  ; per-response opt-out
```

It compresses `text/*`, JSON, JavaScript, XML, any `+json` or `+xml` type and
SVG, whatever the body is except a `File`. A String or `byte[]` stays a
buffered body with a `Content-Length` (and is skipped below `:min-size`). An
`InputStream` or a seq becomes a compressing `InputStream`, and a `:stream` fn
is wrapped so that every write is compressed and flushed straight away, which
means an SSE stream still delivers each event as it's sent. Nothing is
compressed for a `206`, a `204` or `304`, a response that already has a
`Content-Encoding`, or one whose `Cache-Control` says `no-transform`.

A compressed response gets `Content-Encoding: gzip` and `Vary:
Accept-Encoding`, loses its `Content-Length`, and has `-gz` added to its
`ETag` (`"v1"` becomes `"v1-gz"`), since the zipped bytes are a different
entity. Revalidation still works because the middleware strips the `-gz`
from `If-None-Match` and `If-Match` before your handler sees them, and a
`304` answering a `-gz` tag gets the `-gz` back. Ring's `wrap-not-modified`
works on either side of it (`ring_compat_test` runs it inside).

**BREACH.** Don't compress a response that holds a secret, such as a session
or CSRF token, *and* text the visitor controls, such as an echoed search
term. An attacker who can make the victim's browser send requests can recover
the secret from the compressed sizes, through TLS too. The middleware can't
tell such a response apart from any other, so answer `false` from
`:compress?` for it, or leave that route unwrapped.

### Static files

`plumeria.static/wrap-static` serves a directory, and is enough for a built
site or a single-page app with nothing in front of it:

```clojure
(require '[clojure.string :as str]
         '[plumeria.static :as static])

(def app
  (static/wrap-static api-routes "dist"
                      {:spa-fallback  "index.html"
                       ;; hashed build output can be cached for good; anything
                       ;; else (nil) gets no Cache-Control and revalidates
                       :cache-control (fn [path] (when (str/starts-with? path "assets/")
                                                   "public, max-age=31536000, immutable"))}))
```

A GET or HEAD for a file under the root gets a `Content-Type`, an `ETag`
and `Last-Modified`, and `304`, `206` (one byte range, so video seeks and
`curl -C -` resumes) or `416` as the request asks. A directory serves its
`index.html`, and a directory asked for without its slash gets a `301` to
it. Everything else goes to your handler: another method, a path outside
`:prefix`, a missing file, and any path that isn't safe (`..`, an encoded
`/` or `\`, a NUL, a dotfile other than `/.well-known/`, a symlink). An
unsafe path looks exactly like a missing one.

With `:spa-fallback`, a GET your handler answers `404`, from a browser
asking for HTML (`Accept: text/html`) for a path whose last segment has no
dot, gets that file instead, with `Cache-Control: no-cache` (only a
`:cache-control` fn can override it). So your routes still win, an API path
keeps its 404, and a missing `/app.js` is never answered with HTML.

Files up to 1 MiB are kept in memory and re-checked at most once a second,
with a gzipped copy of text types for clients that accept it (a `Range`
request always gets the plain bytes). Larger files are sent from disk.

| option | default | |
|---|---|---|
| `:prefix` | `nil` | mount point, e.g. `"/assets"` |
| `:index-files` | `["index.html"]` | tried in order for a directory |
| `:allow-symlinks?` | `false` | follow symlinks that stay inside the root |
| `:cache-control` | `nil` | a String for every file, or a fn of the path under the root |
| `:spa-fallback` | `nil` | a file under the root for the browser navigations above |
| `:mime-types` | | extension to `Content-Type`, merged over `default-mime-types` |
| `:cache?` | `true` | keep small files in memory |
| `:cache` | one per mount | a `(static/new-cache)` to share between mounts |
| `:stat-window-ms` | `1000` | how long a cached file is trusted without a stat |
| `:max-cache-file-bytes` | 1 MiB | largest file held in memory |
| `:max-cache-bytes` | 64 MiB | all held files together (gzip copies come on top, so real memory can reach about twice this) |
| `:max-cache-entries` | `4096` | |
| `:gzip?` | `true` | keep and send gzip copies of held text files |
| `:gzip-min-size` | `1024` | smallest file worth gzipping |

**A file counts as changed only when its size or modification time does**, as
with nginx. A deploy that keeps both, say a build that sets every file to one
date for reproducibility (`SOURCE_DATE_EPOCH`), has to touch the files it
changed or use content-hashed names, or browsers and the cache keep the old
copy.

For a file your handler picks itself, such as a download behind a login,
return it as the `:body` and wrap the handler in
`plumeria.files/wrap-file-conditions` to get the same validators, `304`s and
ranges. A handler can also answer part of a file directly with
`(plumeria.response/file-range file offset length)`.

Files are opened and read on a disk pool the server keeps, never on the
connection fibers, so a slow disk can't stall other requests. Its size is
`:file-threads` (default one per CPU), and each request carries the pool as
`:plumeria/file-pool`. Nothing in this path bypasses the connection's own
writer, so file bodies go out over HTTPS the same way.

### Access log and stats

`:access-log` takes a fn that's called once for every response plumeria
writes, its own rejects (400, 408, 413, 431, 505) included, with an entry
map: `:request-method :uri :query-string :protocol :status :bytes
:duration-ms :remote-addr :user-agent :referer :time-ms`, and `:websocket?`
for a 101 (logged when the upgrade is answered). `:bytes` is what actually
went out, head included (plaintext bytes under TLS). For a request line that
didn't parse, the method, URI and protocol are nil.

```clojure
(require '[plumeria.log :as log])

(http/run-server handler {:port 18090 :access-log log/print-log})
;; 127.0.0.1 - - [08/Nov/2026:01:02:03 +0000] "GET /a?x=1 HTTP/1.1" 200 59 "-" "curl/8.7.1"
```

`log/print-log` writes NCSA combined lines from one agent, so lines never
interleave and a connection never waits on stdout; `log/common-log-line`
is the formatter on its own. Values are escaped the way Apache escapes them
(`\\`, `\"`, control bytes as `\xhh`), so a client can't forge a line. Your own
fn runs on the connection's fiber, so like a handler it must not block; one
that throws is ignored.

`(http/server-stats handle)` answers `{:connections :websockets :requests
:responses {:1xx :2xx :3xx :4xx :5xx}}`: the first two are open now, the
rest count every response since the server started.

### Async handlers

With `:async? true`, plumeria calls Ring's three-argument form,
`(handler request respond raise)`, which Jetty's and http-kit's adapters
take too. `respond` takes the response map and `raise` an exception; either
may be called from any thread or fiber, before or after the handler returns:

```clojure
(http/run-server
  (fn [req respond raise]
    (future
      (try (respond {:status 200 :body (slow-lookup (:uri req))})
           (catch Exception e (raise e)))))
  {:port 18090 :async? true})
```

The connection waits, parked, for the first answer. A `raise` is answered 500
and reported as `:handler-threw`, like a sync handler's throw. If neither
comes within `:async-timeout-ms` (default 30000), the client gets 503, the
connection closes, and `:on-error` sees `:async-timeout`. Only the first
answer counts: a later `respond` has its body closed and is dropped, and a
later `raise` (or a throw after `respond`) is reported. Everything after the
answer is the same as in sync mode: keep-alive, streamed bodies, files,
WebSocket listeners, and `:stream-body` request bodies, which stay readable
until the answer.

Every handler in the stack must take three arguments in this mode, since
Ring has no way to tell the forms apart. plumeria's router, `wrap-gzip`,
`wrap-static`, `wrap-file-conditions`, `wrap-hsts` and `redirect-handler`
take both, and so do `wrap-multipart-params` and most of ring-core's
middleware.
A 1-argument route handler under the async router fails with an arity
error, answered 500.

### Handler pools

A handler that calls into C and waits there (a database driver, an image
library, `sleep(3)` through FFI) holds the OS thread it runs on. Connections
are fibers spread over a few carrier threads, and a fiber stays on its
carrier for life, so every connection queued behind that carrier waits too.
`:handler-pool` moves picked handlers off the connection fibers onto a
`jolt.fibers` pool of their own:

```clojure
;; every handler on a pool of 8 carriers, made and shut down by the server
(http/run-server app {:port 18090 :handler-pool {:size 8}})

;; only the requests the predicate picks
(http/run-server app {:port 18090
                      :handler-pool {:size 8 :when #(str/starts-with? (:uri %) "/report")}})

;; a pool the app made and owns; the server never shuts it down
(def reports (fib/pool {:name :reports :size 4}))
(http/run-server app {:port 18090 :handler-pool reports})
(http/run-server app {:port 18090 :handler-pool {:pool reports :when report?}})
```

The value is a pool, or a map with exactly one of `:pool` or `:size` (a
positive integer) and an optional `:when`. `:when` gets the request the handler
will get and answers truthy to run it on the pool; a var works, and a throw
from it is answered 500 like a handler's. Leaving it out, or `true`, picks every
request. A bad value throws `ex-info` before anything binds. A `:size` pool is
named `:plumeria-handler` and shut down by the stop fn after the drain; a
`:pool` you pass outlives the server. `run-server`'s handle has the pool as
`:handler-pool` (`nil` when off).

For a picked request the handler runs on the pool and the connection fiber
parks until it answers. The response body runs there too: a `:stream` fn, an
`InputStream` body and a lazy seq are produced on the pool and written by the
connection fiber. A `:stream-body` request body is read from the pool, so its
`100 Continue` goes out from there. Async handlers (`:async? true`) are called
on the pool, and the connection waits for `respond` as before. Throws are
answered the same as without a pool (500 and `:handler-threw`, an `Error`
closes the connection), dynamic bindings reach the handler, and a pool that
was shut down answers 500. `File` bodies already go to the disk pool
(`:file-threads`) and are unchanged.

Size it like a thread pool: about as many carriers as calls you expect to be
blocked at once. A pool carrier stuck in a call still holds every fiber queued
on it, so a pool that's too small queues picked requests behind each other,
though the unpicked ones keep going. Two things the pool can't fix:

- **Bind blocking C calls with `{:blocking true}`.** Without it
  (`(ffi/defcfn c-sleep "usleep" [:uint32] :int)`), Chez's collector waits for
  the call to return before it can run, so any thread that allocates stalls
  until then, pool or not. Measured on jolt 0.8.25: an allocating fiber waited
  1.44 s behind a 1.5 s `usleep` on a pool carrier, and 40 ms once the binding
  had `{:blocking true}`.
- **Stop can't interrupt a stuck call.** The drain waits up to its timeout for
  a handler to answer, then the stop fn answers `false`, like any connection
  that won't finish.

Cost, measured on jolt 0.8.25 with every request on the pool (keep-alive
`/plaintext`, `ab -k`, six rotated rounds against `main`): 0.81 of `main` at
c=10 and 0.94 at c=100, about 8 µs per picked request. With the option off
the server ran at 1.02 / 1.16 of `main`, within this host's noise
([benchmark/README.md](benchmark/README.md#handler-pools-plumeria_handler_pooln-plumeria-only)).

### Multipart uploads

Ring's `wrap-multipart-params` needs Apache commons-fileupload, which doesn't
run on Jolt (and `plumeria.multipart` needs `jolt-lang/multipart` in your
`deps.edn`, see Requirements). `plumeria.multipart/wrap-multipart-params` takes its place with
the same request shape: a `multipart/form-data` request gets
`:multipart-params` (string keys; a repeated name collects into a vector),
merged into `:params`.

```clojure
(require '[plumeria.multipart :refer [wrap-multipart-params]])

(http/run-server
  (wrap-multipart-params
    (fn [req]
      (let [{:keys [filename size tempfile]} (get-in req [:params "upload"])]
        {:status 200 :body (str filename ": " size " bytes")})))
  {:port 18090})
```

A file arrives as `{:filename :content-type :tempfile :size}` by default
(`temp-file-store`), or `{:filename :content-type :bytes}` with
`{:store (byte-array-store)}`; any Ring store fn of `{:filename :content-type
:stream}` works. A file is held in memory up to `:memory-threshold` (64 KB)
and then written to a temp file as it arrives. **Temp files are deleted once
the handler has answered**, so copy one to keep it (Ring keeps them an hour).

| option | default | |
|---|---|---|
| `:encoding` | | the charset for every text field, overriding the part's own |
| `:fallback-encoding` | `"UTF-8"` | used when neither the part nor an HTML5 `_charset_` field names one |
| `:store` | `(temp-file-store)` | |
| `:max-file-size` | | bytes per file, checked as they arrive |
| `:max-file-count` | | files per request |
| `:max-field-size` | 1 MiB | bytes per text field |
| `:max-fields-size` | 4 MiB | text field bytes in all |
| `:max-parts` | 1000 | parts per request (past it: 400) |
| `:memory-threshold` | 65536 | bytes of a file kept in memory |
| `:error-handler` | 413 | the answer when a size or count limit is hit |

A malformed body, one missing its closing delimiter, or a boundary over
RFC 2046's 70 characters is 400; a charset this runtime doesn't know is
skipped for the next choice. The request body is plumeria's buffered one
(capped by `:max-body`, 10 MiB) unless the server streams it with
`:stream-body` (true, or a predicate on the request), and then the parts are
read from the socket as they're parsed. Both Ring arities.

### WebSocket

A handler answers an upgrade request with Ring 1.11's
`:ring.websocket/listener`, and plumeria answers 101 and runs the socket on the
connection's fiber. Code written for `ring.websocket` (ring-core) runs as is,
and a plain map listener works without ring-core loaded:

```clojure
(require '[ring.websocket :as ws])   ; ring-core, for send/close and upgrade-request?

(http/run-server
  (fn [req]
    (if (ws/upgrade-request? req)
      {:ring.websocket/listener
       {:on-open    (fn [socket] (ws/send socket "hello"))
        :on-message (fn [socket message] (ws/send socket message))
        :on-close   (fn [socket code reason] (println "closed" code reason))}}
      {:status 200 :body "not a websocket"}))
  {:port 18090})
```

The listener's other keys are `:on-pong`, `:on-ping` (without one, a ping
gets a pong) and `:on-error`; an implementation of
`ring.websocket.protocols/Listener` works too. Text arrives as a String,
binary as a read-only `ByteBuffer`. `:ring.websocket/protocol "chat"` in the
response answers `Sec-WebSocket-Protocol` (a token; anything else is left
out). Headers on a listener response aren't sent with the 101. A request that
isn't a valid handshake gets 400 (426 for a version other than 13), and the
listener is never called.

The socket satisfies Ring's `Socket` and `AsyncSocket`. A send may come from
any fiber or thread: one lock per socket keeps frames whole, async sends go
out in the order they were made, and a send after the close throws
`IOException` (or calls the async `fail`). Listener callbacks run on the
connection's fiber one at a time, so a slow `on-message` holds up pings and
closes; hand long work to a fiber of its own.

Options, under `:websocket` in `run-server`'s map (defaults shown):

| option | default | |
|---|---:|---|
| `:max-frame` | 1048576 | a frame declaring more is refused from its header (1009) |
| `:max-message` | 8388608 | a message over this across fragments is refused (1009) |
| `:ping-ms` | 30000 | a read that waits this long sends a ping; a second one closes (1001, `on-close` 1006) |
| `:close-ms` | 2000 | how long the server waits for the peer's close frame after sending its own |

Unmasked client frames, unknown opcodes, reserved bits and bad control frames
close with 1002, invalid UTF-8 text with 1007, and a listener callback that
throws with 1011 (after `:on-error`, and reported as `:websocket-threw`).
`on-close` is called exactly once, with 1006 when the peer just vanished. A
frame that starts and then stalls for twice `:ping-ms` closes the socket.
Stopping the server sends 1001 to every open socket and refuses new upgrades
with 503. Over HTTPS (`wss://`) nothing changes; each TLS connection keeps
its records in order when several fibers send at once. Websockets count
toward `:max-connections` and stay under `:write-ms`. There's no
permessage-deflate.

### HTTPS

Give the server certificate files and it speaks TLS itself, with no proxy in
front:

```clojure
(http/run-server handler
  {:port 443 :host "0.0.0.0"
   :tls {:certs [{:cert "/etc/letsencrypt/live/example.com/fullchain.pem"
                  :key  "/etc/letsencrypt/live/example.com/privkey.pem"}
                 {:cert "/etc/letsencrypt/live/other.org/fullchain.pem"
                  :key  "/etc/letsencrypt/live/other.org/privkey.pem"}]
         :reload-ms 60000        ; how often the files are checked (default)
         :handshake-ms 10000}    ; a client gets this long to finish its handshake (default)
   :redirect-http {:port 80}})   ; optional: plain HTTP answers 301 to https
```

Each entry is a PEM certificate chain and its key. The server reads the name the
client asks for (SNI) and answers with the first certificate that covers it,
wildcards included. The first entry is the default, for a client that sends no
name or one nothing covers. Names compare without regard to case, and a
trailing dot is ignored. Every pair is loaded and checked before the port is
bound, so a missing file or a key that doesn't match its certificate throws at
start with the file named in the `ex-data`.

The files are checked every `:reload-ms`, and a pair whose size or mtime changed
is loaded again, so a renewal from certbot takes effect within a minute without a
restart. If the new files don't load, say a renewal caught halfway, the old
certificate stays and the failure reaches `:on-error` as `:tls-reload-failed`.
The next check tries again.

Only TLS 1.2 and 1.3 are accepted. Requests carry `:scheme :https`. A client that
connects and never finishes its handshake is closed after `:handshake-ms`, and
one that sends plain HTTP to the TLS port gets no HTTP back, just a closed
connection. Failed handshakes reach `:on-error` as `:tls-handshake-failed`, but
the default hook doesn't print them, since scanners on the open internet make a
lot of them. Past `:max-connections`, a new TLS connection is closed without the
plaintext 503.

`:redirect-http {:port 80}` starts a second, plain listener that answers every
request with a 301 to the same host and path over https. `:https-port` sets the
port in that URL and defaults to the TLS server's own, so behind port 443 the URL
carries no port. A `Host` that isn't a plain host name gets 400 instead of a
redirect. The handle from `run-server` gains `:redirect-port`, and
`stop-server` stops both listeners.

`plumeria.https/wrap-hsts` adds `Strict-Transport-Security` to responses over
https:

```clojure
(https/wrap-hsts handler {:max-age 31536000 :include-subdomains? false :preload? false})
```

Browsers remember that header for `max-age` seconds and then refuse plain HTTP to
the host, so start with a small value until HTTPS is known to work.

**Running on 443 and 80.** Binding ports below 1024 takes root. Started as root,
plumeria can give it up with `:run-as`: it binds every listener (the HTTPS one
and `:redirect-http`'s), becomes that user, checks that it can't get root back,
and only then accepts a connection, so no request is ever served as root.

```clojure
(http/run-server handler {:port 443 :host "0.0.0.0"
                          :tls {:certs [{:cert "/etc/letsencrypt/live/example.com/fullchain.pem"
                                         :key  "/etc/letsencrypt/live/example.com/privkey.pem"}]}
                          :redirect-http {:port 80}
                          :run-as {:user "plumeria"}})
```

`:user` is a name or a uid, and `:group` (optional) a name or a gid. The process
takes the user's groups from the system, so a key group the user belongs to
(Debian's `ssl-cert`, say) still applies. A target of uid or gid 0 is refused,
and so is a user who would keep group 0 (`wheel` or `root`). Already running as
that user, `:run-as` does nothing. Started as anyone else, it throws before
binding. If any step of the drop or its check fails, the listeners are closed and
`run-server` throws.

Certificate reload goes on working only if the new user can read the PEM files.
certbot keeps them root-only, so give the plumeria user's group read access, for
example from a certbot deploy hook:

```sh
chgrp -R plumeria /etc/letsencrypt/live /etc/letsencrypt/archive
chmod 0750 /etc/letsencrypt/live /etc/letsencrypt/archive /etc/letsencrypt/archive/*
chmod 0640 /etc/letsencrypt/archive/*/privkey*.pem
```

When a file can't be read after the drop, reload turns itself off and
`:on-error` gets one `:tls-reload-disabled` event naming the files (the default
hook prints `plumeria: tls-reload-disabled files ...`). Renewed certificates then
load on the next restart.

On Linux under systemd you can skip root entirely: run as the plumeria user with
`User=plumeria` and `AmbientCapabilities=CAP_NET_BIND_SERVICE`, which allows
binding 443 and 80, and leave `:run-as` out.

`bb test` runs unprivileged, so it can't make the real switch. `bb drop-check`
does, as root: `sudo env PATH="$PATH" bb drop-check` starts HTTPS and the redirect
with `:run-as` nobody and checks the ids, that `setuid(0)` fails, that both
listeners answer, and both reload cases. On Linux it also checks that every
thread of the process changed user, so run it on the host you deploy to.

Without `:run-as`, your handler code runs as root, and so does every library it
uses. Keep the handler small and careful then, and serve files only through
`wrap-static`, which refuses paths that leave its root.

One caution for handlers: keep a connection's reads and writes inside the
handler call. A handler that passes a stream's `write!` or a streamed `:body` to
another fiber can interleave writes or write after the connection has ended. Over
HTTPS each connection's OpenSSL calls take a lock, and a write after the end
answers `false`, so the worst case is a garbled or closed connection, the same as
over plain HTTP.

## Run it

With [Babashka](https://babashka.org/) (`bb`) — the task wrappers handle the
`JOLT_PWD` + absolute-path plumbing for you:

```sh
bb doctor        # check jolt is new enough (jolt.socket + jolt.fibers)
bb test          # run the test suite   (bb test socket -> just one ns)
bb smoke         # end-to-end curl gate  => HTTP-SMOKE OK (covers keep-alive reuse)
bb leak-check    # 200-request RSS-stability spot-check
bb emfile-check  # still accepting after running out of fds (H.14)
bb bench         # ab matrix vs minimal Undertow/Jetty (and ring-chez-adapter with RCA=…); benchmark/README.md
bb bench-micro   # the request parser and renderer, microseconds per call
bb metrics       # jolt-metrics: refactoring queue, hotspots, cleanup (report only)
bb metrics:html  # the same as one HTML page, target/metrics.html
bb serve         # run the demo server on :18090
bb tasks         # list everything       (bb info -> grouped cheat-sheet)
```

The tasks use `jolt` from your PATH. Set `JOLT=/path/to/jolt` to use another
one, such as a source checkout's `bin/jolt`.

`bb metrics` runs [jolt-metrics](https://github.com/jlt-commons/jolt-metrics)
over the repo and prints its Markdown report: a refactoring queue worst first,
git hotspots, unused requires and functions nothing mentions, then per-file
numbers and coupling. `bb metrics:edn` gives every finding as data,
`bb metrics:json` a lean JSON report for tools, and `bb metrics:html` one
self-contained page at `target/metrics.html` (or a file you name first). Extra
arguments go to its CLI (an output file, whose extension picks the format,
`--top N`, `--no-git`, `--exclude GLOB`). Findings never fail it; only bad usage does. `.jolt-metrics.edn` counts
`test`, `script`, `benchmark` and `examples` as test code (measured, never
queued) and leaves out the JVM reference servers, tool caches and `docs`. The
`:metrics` alias in `deps.edn` pins the library's version.

<details><summary>…or the raw <code>jolt</code> commands (no bb)</summary>

```sh
./script/smoke.sh          # curl gate  => HTTP-SMOKE OK
jolt -m hello-server       # demo server; curl http://127.0.0.1:18090/hi
jolt -m routed-server      # routing + JSON demo; curl http://127.0.0.1:18090/json

# test suite (absolute paths + JOLT_PWD, so a source-mode bin/jolt, which
# cd's into its checkout, still finds this project; `bb test` does all of
# this, including the -A:test flag ring_compat needs)
for t in socket parse request response conn json router proxy keepalive framing reject chunked stream-body stream body sse lifecycle error gzip file files static tls https privileges websocket async log; do
  JOLT_PWD="$PWD" JOLT_QUIET=1 jolt run "$PWD/test/plumeria/${t}_test.clj"
done
# ring_compat and multipart pull test-alias git deps (ring-core,
# jolt-lang/multipart), so they run with -A:test
for t in ring_compat multipart; do
  JOLT_PWD="$PWD" JOLT_QUIET=1 jolt -A:test run "$PWD/test/plumeria/${t}_test.clj"
done
```
</details>

## Performance

`bb bench` runs `ab` against plumeria and minimal Undertow and Jetty servers,
all on the same bare handler (`benchmark/README.md` has the method and the
caveats). On one M-series Mac, keep-alive, one run on a quiet host
(2026-11-07, jolt v0.8.24):

| | c=10 | c=100 |
|---|---:|---:|
| undertow | 63.4k req/s | 68.9k req/s |
| jetty | 58.1k req/s | 65.8k req/s |
| plumeria | 27.0k req/s | 26.4k req/s |

plumeria's keep-alive cell ranged 27-31k (c=10) and 25-32k (c=100) over six
runs that night. On jolt v0.8.26 (2026-11-11, a busier host, rotated rounds)
it read 19-26k and 20-28k, level with v0.8.25 in the same rounds, while
ring-chez-adapter v0.9.1's `:threads` strategy read 49-76k at c=10.
The gap isn't fibers: a bare `jolt.socket` loop costs about 70 us of server
CPU per request with a fiber per connection and about the same with a
thread, while plumeria cost about 170 us, spent in its own request path
(`P.5`, which has cut it to about 150 us so far). Fewer fiber carriers didn't help plumeria (4 matched 10, and
2 halved it). That machine caps new connections at about 3k/s for every
server, so the non-keep-alive cells there measure the host, not the servers.
A 32 MB GET takes about 0.03 s over loopback, and so does a streamed 32 MB
POST (0.04-0.06 s read whole), now that jolt v0.8.24 ships the socket read
fix (jolt-lang/jolt#1503); it took 0.9 s before. `bb bench-micro` times the request parser and renderer on
their own.

`GZIP=1 bb bench` adds a 12.8 KB JSON page served bare and through
`wrap-gzip`. At c=10 it ran at 27.3k req/s bare and 19.2k compressed, with
the response down from 12,863 to 1,317 bytes. Over loopback the bytes cost
almost nothing, so that gap is compression's CPU price. On a real network
the smaller response usually matters more.

`STATIC=1 bb bench` adds `wrap-static` cells (2026-11-06): with the default
disk pool a cached 12 KB stylesheet ran at 22-27k req/s and its `304` at
25-28k, against 26-33k for the bare `/plaintext` in the same runs, and a 64 MiB file went at about
3.3 GB/s over loopback. While 20 clients downloaded that file, `/plaintext`
kept about a tenth of its throughput with the default disk pool and about
half with `:file-threads 2`, which made the downloads 11 to 16% slower.
Loopback is the worst case here, since the clients share the server's cores
and nothing limits the transfer rate. `benchmark/README.md` has the table.

Over HTTPS (TLS 1.2, an ECDSA P-256 certificate), keep-alive `/plaintext` ran
at 0.85 of the same run's plain rate with 10 clients and 0.76 with 100. New
connections cost about 0.86 ms of server CPU each, handshake and request
together. Ten parallel `openssl s_time` clients opened 2,900 to 4,300 new
connections a second; ab tops out near 300 a second because its single
client is the limit, which `benchmark/README.md` shows. A browser reuses its
connection, so most traffic rides the keep-alive numbers.

## Not yet (deferred to follow-on work)

A supervised worker pool and automatic certificates (ACME). Handler pools
(`:handler-pool`, above) keep a blocking handler off the connection fibers,
but nothing restarts a handler that crashes.

Chunked request bodies are supported. A `Transfer-Encoding: chunked` body is
decoded whole into `:body`, and its trailers are checked and dropped. A
`Transfer-Encoding` with a `Content-Length`, on HTTP/1.0, or with `chunked`
missing, repeated or not last gets `400`, and another coding before `chunked`
gets `501`. The decoder caps a chunk-size line at 4096 bytes, the chunk count at
`(max 16384 (quot max-body 64))`, the wire bytes at `max-body + 65536` and the
trailers at 8192 bytes (`431`). An `Expect: 100-continue` on a chunked request
gets its `100 Continue` before the body is read.

Request bodies can also be streamed. By default a body is read whole, up to
`:max-body`, before the handler runs. Set `:stream-body` to `true`, or to a
predicate on the request map without `:body` such as
`(fn [req] (= "/upload" (:uri req)))`, and a request it picks gets a `:body`
`InputStream` that reads from the socket as the handler consumes it, for
Content-Length and chunked bodies alike, so an upload is never held in memory.
Such a body has its own limits: `:max-stream-body` (default 1 GiB; a larger
`Content-Length` gets `413` before the handler runs) and `:body-read-ms`
(default 30 s), how long one read may wait for bytes. The `100 Continue` goes
out on the handler's first read, so a handler that answers without reading
never invites the upload. A read that fails throws `IOException`; if the
handler lets it escape, the server answers `408`, `400`, `413` or `431` as for
a buffered body and closes the connection. When the handler leaves part of the
body unread, the server drains up to 64 KB of it before responding and keeps
the connection only if that reaches the end.

Request framing is hardened against smuggling (RFC-7230 §3.3.3: `Transfer-Encoding`
other than a lone `chunked` → `400` or `501` as above, invalid/duplicate `Content-Length` → `400`; a non-`tchar` header
field-name — form-feed / vertical-tab / separators / whitespace-before-colon, or
empty — → `400`; a bare `CR`/`LF` anywhere in the head (RFC 9112 §2.2) → `400`;
a pure bare-`LF` blank-line terminator with no `CRLFCRLF` at all → `400`), with
wire-level tests. The request line must be exactly `METHOD SP target SP
HTTP/d.d` with a token method, or it gets `400`. An unsupported but well-formed
version such as `HTTP/9.9` gets `505`. A header line with no colon, including
an obs-fold continuation, gets `400`.

Two clocks bound each connection. Waiting for a request's first byte is bounded
by `:idle-ms` (15 s by default), and running out closes the connection without a
response. From the first byte, the rest of the head and the whole body must
arrive within `:request-ms` (30 s by default), or the client gets `408`. So a
client that drips one byte at a time can't hold a connection open. A kept-alive
connection serves at most `:max-requests` requests (1000 by default, nginx's
`keepalive_requests`), and the response that reaches the cap carries
`Connection: close`.

Responses are checked on the way out. A `HEAD` request gets the headers a GET
would get and no body (a handler that skips building the body can set
`Content-Length` itself), and a `1xx`, `204` or `304` gets no body at all. A
handler header whose value holds a control character such as CR or LF, or
whose name isn't a token, is dropped rather than written. `Connection` is read as a token list, so
`close, TE` closes.

A write to a client that stopped reading gives up after `:write-ms` (30 s by
default) without progress and closes the connection. Past `:max-connections`
(1024 by default) open at once, a new connection gets `503` and is closed. The
stop fn drains: it closes the listening socket and every idle keep-alive
connection, lets in-flight requests finish with `Connection: close` for up to
`:drain-ms` (10 s by default, or pass a number to `stop!`), then closes the
rest. It answers `true` when everything finished in time.

## More

- [`docs/guide/getting-started.md`](docs/guide/getting-started.md): install, run, a minimal echo server.
- [`docs/guide/architecture.md`](docs/guide/architecture.md): the concurrency model, how a connection parks on its socket, the idle window and request deadline.
- [`ROADMAP.md`](ROADMAP.md): what's shipped and what's deliberately deferred.

## Contributing

Before a change, run `bb test` and `bb smoke` (see [Run it](#run-it)); CI is
run by hand for now, so local gates are what a pull request is checked by.
Changes written with an LLM's help are welcome on the same terms as any
other: the person who submits a change owns its quality and correctness.
[AI_POLICY.md](AI_POLICY.md) is the full stance.

## Acknowledgements

Plumeria grew out of [Igropyr](https://github.com/guenchi/Igropyr) by guenchi, a
fault-tolerant, high-concurrency backend framework for Chez Scheme
(Apache-2.0). Igropyr's `libuv.sc` and `http.sc` were the reference for this
project's first version, and its request-framing rules are a reference for the
parser hardening here. No Igropyr code is included.

It runs on [Jolt](https://github.com/jolt-lang/jolt) (EPL-2.0), whose
`jolt.socket` and `jolt.fibers` do the non-blocking work. The first version
productionized the libuv spike in Jolt's examples, on a branch build of Jolt;
in October 2026 it moved onto the sockets and fibers Jolt ships, and the HTTP
layer carried over unchanged.

[ring-chez-adapter](https://github.com/jolt-lang/ring-chez-adapter) (EPL-2.0)
is a reference for HTTP parser hardening.

## The name

A plumeria, or frangipani, is a tropical tree with thick, fragrant flowers of
five waxy petals that overlap in a pinwheel. The petals are often cream with a
yellow centre, and *Plumeria rubra* blushes pink to red toward the edges.

<p align="center"><img src="docs/images/plumeria-1794.jpg" alt="Botanical plate of Plumeria rubra: clusters of pink and white five-petalled flowers with yellow centres above a long green leaf" width="240"></p>

*Plumeria rubra* by Sydenham Edwards, from William Curtis's *Botanical
Magazine*, plate 279 (1794). Public domain, via
[Wikimedia Commons](https://commons.wikimedia.org/wiki/File:The_Botanical_Magazine,_Plate_279_(Volume_8,_1794).png).
The logo in `docs/images/logo.svg` was drawn for this project.

## License

Copyright © 2026 Burin Choomnuan

This program and the accompanying materials are made available under the
terms of the Eclipse Public License 2.0 which is available at
http://www.eclipse.org/legal/epl-2.0. See [LICENSE](LICENSE) and
[NOTICE](NOTICE).
