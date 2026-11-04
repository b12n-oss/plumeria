# Getting started

Plumeria is a Clojure library for a **keep-alive HTTP/1.1 server with one
[Jolt](https://github.com/jolt-lang/jolt) fiber per connection**. It runs on
the **Jolt runtime (Chez Scheme)**, not the JVM.

## 1. Install prerequisites

**Jolt 0.8.15 or newer**, for `jolt.socket`, `jolt.fibers` and read timeouts on a
fiber (it's tested on 0.8.23). Nothing else is needed: no libuv, no native
libraries.

```sh
brew install jolt-lang/jolt/jolt     # or see the Jolt README for other installs
jolt --version
```

If you use [Babashka](https://babashka.org/), `bb doctor` checks that your
`jolt` has what this library needs.

## 2. Run the tests

```sh
cd plumeria
bb test                              # all 18 namespaces
bb test socket                       # just one
```

Without `bb`, run each test file with `jolt run`. Pass an absolute path and set
`JOLT_PWD="$PWD"`, so that a source-mode `bin/jolt` (which changes into its own
checkout) still finds this repo's `deps.edn`. One namespace, `ring_compat`,
pulls ring-core (a test-only git dep) and needs `-A:test`; `bb test` adds that
flag for you.

```sh
for t in socket parse request response conn json router proxy keepalive framing chunked stream-body stream body sse lifecycle error; do
  JOLT_PWD="$PWD" JOLT_QUIET=1 jolt run "$PWD/test/plumeria/${t}_test.clj"
done
# ring_compat pulls ring-core, a test-only git dep, so it runs with -A:test
JOLT_PWD="$PWD" JOLT_QUIET=1 jolt -A:test run "$PWD/test/plumeria/ring_compat_test.clj"
# each prints: Ran N tests. ... 0 failures, 0 errors.
```

## 3. A minimal echo server

The building block is `plumeria.socket`: `listen!`, `accept!`, `read!`,
`write!` and `close!`. Called on a fiber, the ones that could block park the
fiber instead, and Jolt resumes it when the socket is ready. So the code below
reads like plain blocking code, yet one process can hold many connections
without a thread for each.

```clojure
(ns my.echo
  (:require [plumeria.socket :as socket]
            [jolt.fibers :as fib]))

(defn -main [& _]
  (let [server (socket/listen! "0.0.0.0" 18091)]
    (println "echo server on 18091")
    (loop []
      (when-let [client (socket/accept! server)]   ; parks until a client connects
        (fib/spawn                                   ; one fiber per connection
         (fn []
           (let [data (socket/read! client 5000)]    ; parks until data, :eof, or 5 s
             (when-not (= data :eof)
               (socket/write! client data))          ; parks until written
             (socket/close! client))))
        (recur)))))
```

Run it with `jolt -m my.echo`, then `printf ping | nc 127.0.0.1 18091`.

`read!` answers the bytes it read, or `:eof` when the peer closed, the read
failed, or the timeout passed. `write!` answers `true` or `false`. Neither
throws, so a handler branches on the value.

## 4. A keep-alive, routed HTTP server

`plumeria.core/http-listen` does the accept loop and the per-connection
fibers for you, and serves many requests per connection (HTTP/1.1 keep-alive, an
idle timeout, request-size limits), dispatched through `plumeria.router`:

```sh
jolt -m routed-server
# curl http://127.0.0.1:18090/       -> home
# curl http://127.0.0.1:18090/json   -> {"ok":true,"items":[1,2,3]}
```

A handler gets a Ring request map (`:request-method`, `:uri`,
`:query-string`, `:headers`, and a `:body` that is an `InputStream`), so
`(fn [req] {:status 200 :body (str "you asked for " (:uri req))})` is a whole
handler. See `examples/routed_server.clj`. `run-server handler {:port n}` is
the Ring-adapter shape of the same server: it answers a handle whose `:port` is
the port actually bound (`{:port 0}` takes any free one) and `stop-server`
stops it. `http-listen` takes an opts map
(`{:host :max-head :max-body :idle-ms :request-ms :max-requests :write-ms
:max-connections :drain-ms :stream-body :max-stream-body :body-read-ms
:trusted-proxies :on-error}`) to tune the defaults; the README and
`http-listen`'s docstring say what each does. It binds `127.0.0.1` unless
`:host` says otherwise, so pass `{:host "0.0.0.0"}` to serve other machines. It returns at once with a
stop fn. Calling it stops accepting, lets in-flight requests finish, closes
idle connections, and returns `true` once they're all gone (or `false` if some
were still running when `:drain-ms` ran out and had to be closed).

## Where to go next

- [architecture.md](architecture.md): the layers, the concurrency model, and
  the invariants.
