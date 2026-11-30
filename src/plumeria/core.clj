(ns plumeria.core
  "http-listen and run-server: a keep-alive HTTP/1.1 server on Jolt's
  fiber-parking sockets, one jolt.fibers fiber per connection. This namespace
  is the public API; the work lives in plumeria.server (binding, the privilege
  drop, the accept loop, the reaper, the draining stop), plumeria.connection
  (one connection: the keep-alive loop, each request as named steps, the read
  and write deadlines, async handlers and streamed request bodies) and
  plumeria.write (response writing, the file transfer on the disk pool).

  Each connection reads a complete request (via plumeria.conn), handles it,
  writes the response, and either reads the next request (keep-alive) or
  closes. An idle window bounds the wait for each request (and its body) as a
  read deadline; size limits bound the request itself. Streaming responses go
  through a handler's :stream key (see plumeria.response). A java.io.File or
  response/file-range body is opened and read on the server's disk pool
  (:file-threads), never on a connection fiber (F.15); plumeria.static and
  plumeria.files serve directories and answer 304/206/416. Routing lives in
  plumeria.router. With :tls the connections are plumeria.tls TlsConns
  (F.7), loaded only then, and :redirect-http adds a plain listener answering
  with plumeria.https/redirect-handler."
  (:require [plumeria.server :as server]
            [plumeria.write :as write]))

;; The option defaults (see plumeria.server for what each one means).
(def ^:const HOST server/HOST)
(def ^:const PORT server/PORT)
(def ^:const MAX-HEAD server/MAX-HEAD)
(def ^:const MAX-BODY server/MAX-BODY)
(def ^:const IDLE-MS server/IDLE-MS)
(def ^:const REQUEST-MS server/REQUEST-MS)
(def ^:const MAX-REQUESTS server/MAX-REQUESTS)
(def ^:const WRITE-MS server/WRITE-MS)
(def ^:const MAX-CONNECTIONS server/MAX-CONNECTIONS)
(def ^:const DRAIN-MS server/DRAIN-MS)
(def ^:const MAX-STREAM-BODY server/MAX-STREAM-BODY)
(def ^:const BODY-READ-MS server/BODY-READ-MS)
(def ^:const ASYNC-TIMEOUT-MS server/ASYNC-TIMEOUT-MS)

(defn default-on-error
  "The :on-error default: one line on *err* per event, such as
  plumeria: handler-threw GET /users/7: java.lang.IllegalStateException: boom"
  [event]
  (server/default-on-error event))

(defn accepting-count
  "How many accept loops are running (H.17's tests check that none starts
  before the privilege drop)."
  []
  (server/accepting-count))

(defn open-file-transfers
  "How many files the disk pool's producers hold open right now (for tests and
  leak checks; it returns to its start when every transfer has ended)."
  []
  (write/open-file-transfers))

(defn http-listen
  "Listen on `port` and serve each connection with (handler req) on its own
  fiber, keep-alive by HTTP/1.1 rules. `opts` may set :host (the interface to
  bind, default 127.0.0.1; 0.0.0.0 serves every interface), :max-head :max-body
  :idle-ms (wait for a request's first byte; expiry closes silently)
  :request-ms (from a request's first byte to its last; expiry answers 408)
  :max-requests (default 1000; the response that reaches it closes), :write-ms (how long one write may wait on a peer that isn't
  reading; expiry closes the connection), :max-connections (past it a new
  connection gets 503 and is closed), :drain-ms (the stop fn's default
  grace period), :stream-body (nil, true, or a fn of the request map without
  :body; when it says yes, a request with a body gets a :body InputStream that
  reads from the socket as the handler goes, F.12), :max-stream-body (the 413
  cap for such a body, default 1 GiB), :body-read-ms (how long one read of it
  may wait for bytes; expiry answers 408), :trusted-proxies (nil, or addresses
  and CIDR ranges such as [\"127.0.0.1\" \"10.0.0.0/8\"]; a request from one of
  them takes :remote-addr, :scheme, :server-name and :server-port from its
  Forwarded or X-Forwarded-* headers, F.11; a bad entry throws before binding),
  :file-threads (carriers in the server's disk pool, default one per CPU: File
  and response/file-range bodies are opened and read there, never on a
  connection fiber; every request carries the pool as :plumeria/file-pool, F.15),
  :tls (HTTPS, F.7: {:certs [{:cert pem-path :key pem-path} ...] :reload-ms
  60000 :handshake-ms 10000}; SNI picks the first pair whose certificate covers
  the name, the first is the default, changed files are reloaded, every pair is
  checked before binding and a bad one throws; requests get :scheme :https;
  F.19: {:acme {:domains [..] :directory :staging|:production|url :dir path
  :agree-tos true :email .. :ca-file ..}} replaces :certs, needs
  :redirect-http and jolt-lang/crypto, and gets and renews a certificate in
  the background; the handle gains :acme-status, a fn answering
  {:not-after :next-attempt :failures :last-problem}, and :on-error gets
  :acme-issued, :acme-failed and :acme-no-certificate events),
  :redirect-http (with :tls: {:port 80 :https-port <the TLS port>}, a plain
  listener answering 301 to https; run-server's handle gains :redirect-port),
  :access-log (F.18: a fn of one entry map, called after each response
  plumeria writes, rejects included; see plumeria.log for the keys and
  print-log, which writes common-log lines from one agent; the fn runs on
  the connection's fiber, so like a handler it must not block; one that
  throws is ignored), :async? (F.13b: true calls Ring's (handler req respond raise); respond and
  raise may be called from any thread, the first one counts, and a handler
  that calls neither for :async-timeout-ms, default 30000, gets 503 and
  :async-timeout), :handler-ms (A.2: a positive integer, default nil; a handler running
  longer is killed, the client gets 503 and the connection closes, :handler-timeout
  is reported; not with :async?), :run-as (H.17: {:user name-or-uid :group name-or-gid}; after every listener
  binds and before any connection is accepted, the process becomes that user,
  from root, and checks it can't get root back; already being that user is
  a no-op, any other non-root start throws, and a failed drop or check closes
  the listeners and throws; root as the target is refused)
  and :on-error, a fn of one event map
  called when something
  fails that the client didn't cause (default: default-on-error, one line on
  stderr). An event has :type (:handler-threw :render-failed :stream-threw
  :file-failed :header-dropped :write-timeout :accept-failed
  :connection-threw :tls-handshake-failed (with :reason; not printed by the
  default) :tls-reload-failed :tls-reload-disabled (with :files, H.17)
  :websocket-threw (a listener's on-error or on-close threw, F.6) :async-timeout (F.13b)) and, as they apply, :throwable :request :file :files :header
  (a name; never the value) :remote-addr :backoff-ms. The hook runs on the
  connection's fiber, so like a handler it must not block; one that throws
  is ignored.

  Returns at once with a stop fn. (stop!) or (stop! drain-ms) closes the
  listening socket, closes idle keep-alive connections, lets in-flight
  requests finish (each answered with Connection: close) for up to drain-ms,
  then closes whatever is left. It blocks until then and answers true when
  every connection finished in time."
  ([port handler] (http-listen port handler {}))
  ([port handler opts] (:stop (server/start-server! port handler opts))))

(defn run-server
  "The Ring-adapter shape of http-listen: (run-server handler opts) binds and
  serves `handler` as http-listen does, with the port in the map. `opts` is
  http-listen's option map (see its docstring) plus :port, default 3000; a
  :port of 0 takes any free port. Answers at once with a handle, a plain map
  {:port :host :stop}: :port is the port actually bound, :host the interface,
  and ((:stop h)) is the same call as (stop-server h). With :redirect-http
  the handle also has :redirect-port, and with :tls {:acme ..} :acme-status."
  ([handler] (run-server handler {}))
  ([handler opts] (server/start-server! (get opts :port PORT) handler (dissoc opts :port))))

(defn server-stats
  "A run-server handle's live numbers (F.18): {:connections :websockets
  :requests :responses {:1xx :2xx :3xx :4xx :5xx}}; the first two are open
  now, the rest count since start (every response plumeria wrote, its own
  rejects included). With :redirect-http, the main server's."
  [handle]
  ((:stats handle)))

(defn stop-server
  "Stop the server behind `handle` (from run-server): stops accepting, closes
  idle connections, lets in-flight requests finish for up to `drain-ms`
  (default :drain-ms) and closes the rest. Blocks until then and answers true
  when every connection finished in time. Safe to call again: once every
  connection has finished, a further stop answers true at once."
  ([handle] ((:stop handle)))
  ([handle drain-ms] ((:stop handle) drain-ms)))
