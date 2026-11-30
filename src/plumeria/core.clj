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
  (:file-threads), never on a connection fiber; plumeria.static and
  plumeria.files serve directories and answer 304/206/416. Routing lives in
  plumeria.router. With :tls the connections are plumeria.tls TlsConns
 , loaded only then, and :redirect-http adds a plain listener answering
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
  "How many accept loops are running (the :run-as tests check that none
  starts before the privilege drop)."
  []
  (server/accepting-count))

(defn open-file-transfers
  "How many files the disk pool's producers hold open right now (for tests and
  leak checks; it returns to its start when every transfer has ended)."
  []
  (write/open-file-transfers))

(defn http-listen
  "Listen on `port` and serve each connection with (handler req) on its own
  fiber, keep-alive by HTTP/1.1 rules. Returns at once with a stop fn.

  `opts`, every key optional (defaults are the constants above; the guide
  page in docs/guide/ says what each one does):

  Binding and connections (limits-and-timeouts.md)
    :host             interface to bind, \"127.0.0.1\"; \"0.0.0.0\" for all
    :max-connections  1024; past it a new connection gets 503 and is closed
    :max-requests     1000 per connection; the response that reaches it closes
    :drain-ms         10000, the stop fn's default grace period

  Request limits and clocks (limits-and-timeouts.md, requests-and-responses.md)
    :max-head         65536 bytes (431 past it)
    :max-body         10 MiB (413 past it)
    :idle-ms          15000, wait for a request's first byte; closes silently
    :request-ms       30000, first byte to last; answers 408
    :write-ms         30000, one write to a peer that isn't reading; closes
    :stream-body      nil, true or (fn [req-without-body]); yes gives :body as
                      an InputStream read from the socket as the handler goes
    :max-stream-body  1 GiB, the 413 cap for a streamed body
    :body-read-ms     30000, one read of a streamed body; answers 408
    :trusted-proxies  addresses and CIDR ranges, e.g. [\"10.0.0.0/8\"]; their
                      Forwarded / X-Forwarded-* headers set :remote-addr,
                      :scheme, :server-name, :server-port

  Handlers (handlers.md)
    :async?           true calls Ring's (handler req respond raise)
    :async-timeout-ms 30000; an async handler silent that long gets 503
    :handler-ms       nil; a sync handler running longer is killed, 503,
                      connection closed (not with :async?)
    :handler-pool     a jolt.fibers pool or {:pool p | :size n, :when pred}:
                      run the handlers it picks off the connection fibers
    :file-threads     disk pool size, one per CPU; File bodies are read there

  HTTPS and privileges (https.md)
    :tls              {:certs [{:cert pem :key pem} ..] :reload-ms 60000
                      :handshake-ms 10000}, SNI picks the pair; or
                      {:acme {:domains [..] :directory .. :dir ..
                      :agree-tos true}} to get and renew a certificate
    :redirect-http    {:port 80 :https-port n}: a plain listener, 301 to https
    :run-as           {:user u :group g}: drop root after binding, before
                      accepting; throws if the drop or its check fails

  Reporting (logging.md)
    :access-log       (fn [entry]) after each response, rejects included;
                      see plumeria.log/print-log
    :on-error         (fn [event]) for failures the client didn't cause,
                      default default-on-error; logging.md lists the :type
                      values and keys

  :access-log and :on-error run on the connection's fiber, so like a handler
  they must not block; one that throws is ignored.

  (stop!) or (stop! drain-ms) closes the listening socket, closes idle
  keep-alive connections, lets in-flight requests finish (each answered with
  Connection: close) for up to drain-ms, then closes whatever is left. It
  blocks until then and answers true when every connection finished in time."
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
  "A run-server handle's live numbers: {:connections :websockets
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
