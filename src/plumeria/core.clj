(ns plumeria.core
  "http-listen: a keep-alive HTTP/1.1 server on Jolt's fiber-parking sockets.
  Each connection runs on its own jolt.fibers fiber: a loop reads a complete
  request (via plumeria.conn), handles it, writes the response, and either
  reads the next request (keep-alive) or closes. An idle window bounds the wait
  for each request (and its body) as a read deadline; size limits bound the
  request itself. Streaming responses go through a handler's :stream key (see
  plumeria.response). A java.io.File or response/file-range body is opened and
  read on the server's disk pool (:file-threads), never on a connection fiber
  (F.15); plumeria.static and plumeria.files serve directories and answer
  304/206/416. Routing lives in plumeria.router. With :tls the connections
  are plumeria.tls TlsConns (F.7), loaded only then, and :redirect-http adds a
  plain listener answering with plumeria.https/redirect-handler."
  (:require [plumeria.socket :as socket]
            [plumeria.conn :as conn]
            [plumeria.https :as https]
            [plumeria.privileges :as privileges]
            [plumeria.proxy :as proxy]
            [plumeria.response :as response]
            [plumeria.write :as write]
            [plumeria.connection :as connection]
            [clojure.string :as str]
            [jolt.fibers :as fib]))

;; Loopback unless :host says otherwise, so a server is only reachable from the
;; network when asked to be.
(def ^:const HOST "127.0.0.1")
;; run-server's default port, as ring-chez-adapter and most Ring adapters use.
(def ^:const PORT 3000)
(def ^:const MAX-HEAD 65536)
(def ^:const MAX-BODY (* 10 1024 1024))
(def ^:const IDLE-MS 15000)
(def ^:const REQUEST-MS 30000)
(def ^:const MAX-REQUESTS 1000)                         ; nginx keepalive_requests
(def ^:const WRITE-MS 30000)
(def ^:const MAX-CONNECTIONS 1024)
(def ^:const DRAIN-MS 10000)
;; how long stop waits, after the drain, for TLS connection fibers to release
;; their SSLs before it frees the certificate contexts (F.7)
(def ^:private ^:const STOP-WAIT-MS 1000)
;; F.12: a body the :stream-body predicate picks is read as the handler goes,
;; under its own size cap and a per-read timeout; at most this much of what the
;; handler left unread is drained before the connection can be reused.
(def ^:const MAX-STREAM-BODY 1073741824)
;; :file-threads default: the disk pool gets one carrier per CPU. Measured
;; 2026-11-06 against 2 and 2x (benchmark/README.md, Static files): fastest for
;; a large download; 2 keeps other requests faster while 20 downloads run.
(defn- default-file-threads [] (fib/carrier-count))
(def ^:const BODY-READ-MS 30000)
(def ^:const ASYNC-TIMEOUT-MS 30000)
;; H.14: the accept loop's backoff after a failed accept, doubling from the
;; first to the cap and reset by the next connection.
(def ^:private ^:const ACCEPT-BACKOFF-MS 10)
(def ^:private ^:const ACCEPT-BACKOFF-MAX-MS 1000)

;; ---- the :on-error hook (F.10) ----------------------------------------------
;; Failures the client doesn't cause (a handler or a body that throws, a file
;; that can't be read, a dropped header, a stalled write, a failed accept, an
;; unexpected throw) reach (:on-error opts) as one event map. Malformed
;; requests, size limits, timeouts and closed peers are routine and stay out.

(defn default-on-error
  "The :on-error default: one line on *err* per event, such as
  plumeria: handler-threw GET /users/7: java.lang.IllegalStateException: boom"
  [{:keys [type throwable request header file files remote-addr backoff-ms]}]
  ;; a failed TLS handshake is routine on the open internet (scanners, plain
  ;; HTTP on the TLS port), so it reaches :on-error but isn't printed
  (when-not (= type :tls-handshake-failed)
   (binding [*out* *err*]
    (println
     (str "plumeria: " (name type)
          (when request
            (str " " (str/upper-case (name (:request-method request))) " " (:uri request)))
          (when header (str " header " header))
          (when file (str " file " file))
          (when (seq files) (str " files " (str/join " " files)))
          (when remote-addr (str " from " remote-addr))
          (when backoff-ms (str " backoff " backoff-ms " ms"))
          (when throwable
            (str ": " (.getName (class throwable)) ": " (.getMessage ^Throwable throwable))))))))

(defn- reap-overdue-writes! [conns opts]
  (let [now (conn/now-ms)]
    (doseq [{:keys [client write-until]} (vals @conns)]
      (when-let [t @write-until]
        (when (> now t)
          ;; cleared here so the next tick doesn't report the same write again
          (reset! write-until nil)
          (connection/report! opts {:type :write-timeout :remote-addr (socket/remote-addr client)})
          (socket/close! client))))))

(defn- start-reaper!
  "Check every connection's write deadline a few times per :write-ms (at most
  every 250 ms), until the server has stopped and every connection is gone."
  [{:keys [conns stopping]} opts]
  (let [tick (max 10 (min 250 (quot (:write-ms opts) 4)))]
    (fib/spawn
     (fn []
       (loop []
         (Thread/sleep tick)
         (reap-overdue-writes! conns opts)
         (when-not (and @stopping (empty? @conns)) (recur)))))))

;; ---- connection cap and graceful stop (H.13) -------------------------------
(defn- refuse!
  "Answer 503 and close, on a fiber of its own so the accept loop never waits.
  The request (if any) is never read, so a client that already sent one may
  see a reset in place of the 503; either way it is refused."
  [client]
  (fib/spawn
   (fn []
     (try
       (socket/write! client (.getBytes (response/render {:status 503 :body "service unavailable"}
                                                         "close")
                                        "UTF-8"))
       (finally (socket/close! client))))))

(defn- idle?
  "Whether a connection is waiting for its next request: the window is armed
  (see arm-window!) and no byte of a request has arrived."
  [{:keys [window]}]
  (let [w @window] (boolean (and w (nil? (:started-at w))))))

(defn- tell-going-away!
  "Send websocket `w` a 1001 close on a fiber of its own, since a close frame
  can park behind a peer that isn't reading."
  [w]
  (fib/spawn (fn [] (try ((requiring-resolve 'plumeria.websocket/close!) w 1001 "going away")
                         (catch Throwable _ nil)))))

(defn- tell-websockets!
  "Tell every open websocket not yet in `told` (an atom of ids) that the
  server is going away (F.6)."
  [conns told]
  (doseq [[id e] @conns
          :let  [w (some-> (:ws e) deref)]
          :when (and w (not (@told id)))]
    (swap! told conj id)
    (tell-going-away! w)))

(defn- close-idle!
  "Close every connection waiting for its next request."
  [conns]
  (doseq [e (vals @conns)]
    (when (idle? e) (socket/close! (:client e)))))

(defn- close-all!
  "Close every remaining connection."
  [conns]
  (doseq [e (vals @conns)] (socket/close! (:client e))))

(defn- drain!
  "Stop accepting, close idle connections, and give in-flight requests
  `drain-ms` to finish (each closes after its response, since keep-alive is
  off once :stopping is set). A connection that goes idle meanwhile is closed
  on the next pass. Past the deadline, every remaining connection is closed.
  Answers true when every connection finished in time, false otherwise."
  [ss {:keys [conns stopping]} drain-ms]
  (reset! stopping true)                ; first, so no response after this keeps alive
  (socket/close! ss)
  (let [deadline (+ (conn/now-ms) drain-ms)
        told     (atom #{})]
    (loop []
      ;; every pass, so a websocket upgraded after the first pass is told too
      (tell-websockets! conns told)
      (close-idle! conns)
      (cond
        (empty? @conns) true
        (>= (conn/now-ms) deadline) (do (close-all! conns) false)
        :else (do (Thread/sleep 10) (recur))))))

(defn- wrap-client
  "The connection's client: the TLS wrap of `sock`, or `sock`. nil when the
  wrap refused it."
  [sock write-until opts]
  (if-let [t (::tls opts)]
    ((:wrap t) sock {:write-until write-until :write-ms (:write-ms opts)})
    sock))

(defn- register-and-serve!
  "Register `client` under a fresh id and serve it on its own fiber."
  [client write-until {:keys [ids server] :as acceptor}]
  (let [id    (swap! ids inc)
        entry {:client client :window (atom nil) :write-until write-until
               :ws (atom nil)}
        drop! (fn [] (swap! (:conns server) dissoc id)
                (socket/close! client) (socket/release! client))]
    ;; register, THEN check :stopping: a drain! that has already
    ;; seen the registry empty and returned set :stopping first,
    ;; so a connection accepted around it is closed here rather
    ;; than served after stop! reported everything drained
    (swap! (:conns server) assoc id entry)
    (if @(:stopping server)
      (drop!)
      (try (connection/serve-connection id entry acceptor)
           (catch Exception _ (drop!))))))

(defn- admit!
  "Take an accepted `sock`: refuse it past :max-connections, else register
  it under a fresh id and serve it on its own fiber. `acceptor`: {:ids
  :handler :opts :server}."
  [sock {:keys [opts server] :as acceptor}]
  (cond
    (>= (count @(:conns server)) (:max-connections opts))
    ;; no plaintext 503 on a TLS port: the client would read garbage
    (if (::tls opts) (socket/close! sock) (refuse! sock))
    ;; checked before wrapping too: once stop! has begun, a TLS socket must not
    ;; take a new SSL (the check after registering stays for plaintext)
    (and (::tls opts) @(:stopping server))
    (socket/close! sock)
    :else
    (let [write-until (atom nil)
          client      (wrap-client sock write-until opts)]
      (if (nil? client)
        (socket/close! sock)
        (register-and-serve! client write-until acceptor)))))

(def ^:private accepting
  "How many accept loops are running (H.17's tests check that none starts
  before the privilege drop)."
  (atom 0))

(defn accepting-count [] @accepting)

(defn open-file-transfers
  "How many files the disk pool's producers hold open right now (for tests and
  leak checks; it returns to its start when every transfer has ended)."
  []
  (write/open-file-transfers))

(defn- with-defaults
  "`opts` with every option default filled in."
  [opts]
  (-> (merge {:host HOST :max-head MAX-HEAD :max-body MAX-BODY :idle-ms IDLE-MS
              :request-ms REQUEST-MS :max-requests MAX-REQUESTS
              :write-ms WRITE-MS :max-connections MAX-CONNECTIONS
              :drain-ms DRAIN-MS :on-error default-on-error
              :stream-body nil :max-stream-body MAX-STREAM-BODY
              :body-read-ms BODY-READ-MS :trusted-proxies nil
              :async? false :async-timeout-ms ASYNC-TIMEOUT-MS
              :file-threads nil} opts)
      (update :file-threads #(or % (default-file-threads)))))

(defn- bind-one!
  "The first half of a server start: fill in the option defaults, parse
  :trusted-proxies, load :tls, and bind `port` on (:host opts). Accepts
  nothing yet. Answers {:ss :opts :tls}; unbind! undoes it."
  [port opts]
  (let [opts   (with-defaults opts)
        ;; parsed before binding, so a bad entry throws with no port taken
        opts   (assoc opts ::proxy-ranges (proxy/trusted-ranges (:trusted-proxies opts)))
        ;; certificates are loaded and checked before binding too (F.7); the
        ;; namespace loads only here, so plaintext never loads OpenSSL
        tls    (when (:tls opts)
                 ((requiring-resolve 'plumeria.tls/server)
                  (:tls opts) {:on-error (fn [e] (connection/report! opts e))}))
        opts   (cond-> opts tls (assoc ::tls tls))
        ss     (try (socket/listen! (:host opts) port)
                    (catch Throwable e
                      (when tls ((:stop tls)))
                      (throw e)))]
    {:ss ss :opts opts :tls tls}))

(defn- unbind!
  "Undo bind-one!: close the listener and free the TLS contexts."
  [{:keys [ss tls]}]
  (try (socket/close! ss) (catch Throwable _ nil))
  (when tls (try ((:stop tls)) (catch Throwable _ nil))))

(defn- accept-loop!
  "Accept on `ss` until the listener closes, admitting each connection; out of
  fds, or a connection aborted before we took it, waits and retries rather
  than ending the loop (H.14). The pending connection stays in the kernel
  backlog until an accept succeeds."
  [ss {:keys [opts] :as acceptor}]
  (fib/spawn
   (fn []
     (try
       (loop [backoff ACCEPT-BACKOFF-MS]
         (let [client (socket/accept! ss)]
           (cond
             (nil? client) nil               ; the listener closed: stop! ran
             (= :failed client)
             (do (connection/report! opts {:type :accept-failed :backoff-ms backoff})
                 (Thread/sleep backoff)
                 (recur (min ACCEPT-BACKOFF-MAX-MS (* 2 backoff))))
             :else
             (do (admit! client acceptor)
                 (recur ACCEPT-BACKOFF-MS)))))
       (finally (swap! accepting dec))))))

(defn- stats-fn
  "The handle's :stats fn over the server's counters (F.18)."
  [server]
  (fn [] {:connections (count @(:conns server))
          :websockets  @(:websockets (:stats server))
          :requests    @(:requests (:stats server))
          :responses   @(:responses (:stats server))}))

(defn- free-tls-when-gone!
  "drain! closed every socket, but a fiber still in a handshake or a read uses
  its SSL until its finally releases it; the contexts are freed only once
  every connection is gone (a handler that outlives the drain leaves them
  allocated)."
  [tls server]
  (let [end (+ (conn/now-ms) STOP-WAIT-MS)]
    (loop []
      (when (and (seq @(:conns server)) (< (conn/now-ms) end))
        (Thread/sleep 5) (recur))))
  (when (empty? @(:conns server)) ((:stop tls))))

(defn- stop-fn
  "The handle's (stop!) / (stop! drain-ms) for a listener bind-one! bound."
  [{:keys [ss opts tls]} server pool]
  (fn stop!
    ([] (stop! (:drain-ms opts)))
    ([drain-ms] (let [drained (drain! ss server drain-ms)]
                  ;; returns at once; a producer stuck in a read ends
                  ;; when the read returns and its put is refused
                  (fib/shutdown! pool)
                  (when tls (free-tls-when-gone! tls server))
                  drained))))

(defn- serve-one!
  "The second half: start the disk pool, the reaper and the accept loop on a
  listener bind-one! bound, serving each connection with `handler` on its own
  fiber. Answers the server handle {:port <bound port> :host <interface>
  :stop <stop fn>}; http-listen hands out the :stop alone, run-server the
  whole handle."
  [{:keys [ss opts] :as bound} handler]
  (let [;; made once the port is bound, so a failed bind leaves no threads
        pool   (fib/pool {:name :plumeria-file :size (:file-threads opts)})
        opts   (assoc opts ::file-pool pool)
        server {:conns (atom {}) :stopping (atom false) :stats (connection/new-stats)}]
    (start-reaper! server opts)
    (swap! accepting inc)
    (accept-loop! ss {:ids (atom 0) :handler handler :opts opts :server server})
    {:port  (socket/bound-port ss)
     :host  (:host opts)
     :stats (stats-fn server)
     :stop  (stop-fn bound server pool)}))

(defn- bind-listeners!
  "Bind the server on `port` and, with :redirect-http `rd`, the plain
  listener; a failed second bind unbinds the first. Answers [main red]."
  [port opts rd]
  (let [main (bind-one! port opts)
        red  (when rd
               (try (bind-one! (get rd :port 80) (dissoc opts :tls))
                    (catch Throwable e (unbind! main) (throw e))))]
    [main red]))

(defn- drop-privileges!
  "With a :run-as `target`, become it after the last bind (H.17); a throw
  unbinds every listener in `bound`."
  [target drop-f main bound]
  (try
    (when target
      (drop-f target)
      ;; the new user may not be able to read the PEM files: then reload
      ;; turns itself off, with one :tls-reload-disabled event
      (when-let [tls (:tls main)]
        ((requiring-resolve 'plumeria.tls/after-drop!) tls)))
    (catch Throwable e
      (run! unbind! bound)
      (throw e))))

(defn- serve-redirect!
  "Serve the :redirect-http listener `red` beside the running `main-h`: the
  handle gains :redirect-port, and its :stop stops the redirect listener,
  then the TLS server."
  [main-h red rd opts]
  (let [red-h (try (serve-one! red (https/redirect-handler
                                    {:https-port (or (:https-port rd) (:port main-h))}))
                   (catch Throwable e
                     ((:stop main-h) 0)
                     (unbind! red)
                     (throw e)))]
    (assoc main-h
           :redirect-port (:port red-h)
           :stop (fn stop!
                   ([] (stop! (get opts :drain-ms DRAIN-MS)))
                   ([drain-ms] (let [a ((:stop red-h) drain-ms)
                                     b ((:stop main-h) drain-ms)]
                                 (and a b)))))))

(defn- start-server!
  "Bind every listener, drop privileges, then serve (H.17). The listeners are
  the server on `port` and, when :redirect-http {:port p :https-port hp} is
  given (F.7), a plain-HTTP one answering every request with a 301 to https
  on `hp` (default: the TLS server's bound port). :run-as is resolved before
  anything binds; after the last bind the process becomes that user and the
  drop is checked, and only then does any accept loop start. A :run-as that
  can't work (not root, not already the target) throws before any bind. A
  throw at any point after a bind, serving included, closes every listener
  bound so far and frees the TLS contexts. ::drop-fn is a test seam, not API."
  [port handler opts]
  (let [rd         (:redirect-http opts)
        _          (when (and rd (not (:tls opts)))
                     (throw (ex-info "plumeria: :redirect-http needs :tls" {})))
        target     (some-> (:run-as opts) privileges/resolve-run-as)
        ;; not root and not already the target: say so before binding, not
        ;; with a bind error on 443 or a moment's bind elsewhere
        _          (some-> target privileges/assert-can-drop!)
        drop-f     (get opts ::drop-fn privileges/drop!)
        opts       (dissoc opts :redirect-http :run-as ::drop-fn)
        [main red] (bind-listeners! port opts rd)
        bound      (filterv some? [main red])]
    (drop-privileges! target drop-f main bound)
    (let [main-h (try (serve-one! main handler)
                      (catch Throwable e (run! unbind! bound) (throw e)))]
      (if red (serve-redirect! main-h red rd opts) main-h))))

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
  checked before binding and a bad one throws; requests get :scheme :https),
  :redirect-http (with :tls: {:port 80 :https-port <the TLS port>}, a plain
  listener answering 301 to https; run-server's handle gains :redirect-port),
  :access-log (F.18: a fn of one entry map, called after each response
  plumeria writes, rejects included; see plumeria.log for the keys and
  print-log, which writes common-log lines from one agent; the fn runs on
  the connection's fiber, so like a handler it must not block; one that
  throws is ignored), :async? (F.13b: true calls Ring's (handler req respond raise); respond and
  raise may be called from any thread, the first one counts, and a handler
  that calls neither for :async-timeout-ms, default 30000, gets 503 and
  :async-timeout), :run-as (H.17: {:user name-or-uid :group name-or-gid}; after every listener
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
  ([port handler opts] (:stop (start-server! port handler opts))))

(defn run-server
  "The Ring-adapter shape of http-listen: (run-server handler opts) binds and
  serves `handler` as http-listen does, with the port in the map. `opts` is
  http-listen's option map (see its docstring) plus :port, default 3000; a
  :port of 0 takes any free port. Answers at once with a handle, a plain map
  {:port :host :stop}: :port is the port actually bound, :host the interface,
  and ((:stop h)) is the same call as (stop-server h)."
  ([handler] (run-server handler {}))
  ([handler opts] (start-server! (get opts :port PORT) handler (dissoc opts :port))))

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
