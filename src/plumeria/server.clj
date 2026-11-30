(ns plumeria.server
  "The server: option defaults, binding (and plumeria.tls when :tls is
  given), the privilege drop (H.17), the accept loop with its connection cap
  and backoff, the write-deadline reaper, and the draining stop. Each
  accepted connection is registered and handed to plumeria.connection on a
  fiber of its own. plumeria.core is the public face of start-server!.

  The internal option keys keep plumeria.core's namespace
  (:plumeria.core/tls, :plumeria.core/file-pool, :plumeria.core/proxy-ranges,
  :plumeria.core/drop-fn)."
  (:require [plumeria.socket :as socket]
            [plumeria.conn :as conn]
            [plumeria.connection :as connection]
            [plumeria.handler-pool :as hp]
            [plumeria.https :as https]
            [plumeria.privileges :as privileges]
            [plumeria.proxy :as proxy]
            [plumeria.response :as response]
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

(defn- connection-suffixes
  "The text the request and connection fields add to the line, in print
  order; nil for a field the event lacks."
  [{:keys [request header file files remote-addr backoff-ms]}]
  [(when request
     (str " " (str/upper-case (name (:request-method request))) " " (:uri request)))
   (when header (str " header " header))
   (when file (str " file " file))
   (when (seq files) (str " files " (str/join " " files)))
   (when remote-addr (str " from " remote-addr))
   (when backoff-ms (str " backoff " backoff-ms " ms"))])

(defn- acme-suffixes
  "The text the ACME and failure fields add to the line, in print order; nil
  for a field the event lacks (F.19)."
  [{:keys [step problem not-after retry-in-ms hint domains reason handler-ms throwable]}]
  [(when (seq domains) (str " " (str/join "," domains)))
   (when reason (str " " (name reason)))
   (when handler-ms (str " after " handler-ms " ms"))
   (when step (str " " (name step)))
   (when problem (str ": " (get problem "type") " " (get problem "detail")))
   (when not-after (str ", certificate expires " (.toInstant ^java.util.Date not-after)))
   (when retry-in-ms (str ", retry in " retry-in-ms " ms"))
   (when hint (str ", " hint))
   (when throwable
     (str ": " (.getName (class throwable)) ": " (.getMessage ^Throwable throwable)))])

(defn- error-suffixes [event]
  (concat (connection-suffixes event) (acme-suffixes event)))

(defn default-on-error
  "The :on-error default: one line on *err* per event, such as
  plumeria: handler-threw GET /users/7: java.lang.IllegalStateException: boom"
  [{:keys [type] :as event}]
  ;; a failed TLS handshake is routine on the open internet (scanners, plain
  ;; HTTP on the TLS port), so it reaches :on-error but isn't printed
  (when-not (= type :tls-handshake-failed)
    (binding [*out* *err*]
      (println (apply str "plumeria: " (name type) (error-suffixes event))))))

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
  (see plumeria.connection's arm-window!) and no byte of a request has arrived."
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
  (if-let [t (:plumeria.core/tls opts)]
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
    (if (:plumeria.core/tls opts) (socket/close! sock) (refuse! sock))
    ;; checked before wrapping too: once stop! has begun, a TLS socket must not
    ;; take a new SSL (the check after registering stays for plaintext)
    (and (:plumeria.core/tls opts) @(:stopping server))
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

(defn accepting-count
  "How many accept loops are running."
  []
  @accepting)

(defn- check-handler-ms!
  "Throws unless :handler-ms is nil or a positive integer, and not combined
  with :async? (which has :async-timeout-ms)."
  [{:keys [handler-ms async?]}]
  (when (some? handler-ms)
    (when-not (and (integer? handler-ms) (pos? handler-ms))
      (throw (ex-info (str "plumeria: :handler-ms must be a positive integer, got " (pr-str handler-ms))
                      {:handler-ms handler-ms})))
    (when async?
      (throw (ex-info "plumeria: :handler-ms doesn't apply to :async? handlers; use :async-timeout-ms"
                      {:handler-ms handler-ms})))))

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
              :file-threads nil :handler-ms nil} opts)
      (update :file-threads #(or % (default-file-threads)))))

(defn- bind-one!
  "The first half of a server start: fill in the option defaults, parse
  :trusted-proxies, load :tls, and bind `port` on (:host opts). Accepts
  nothing yet. Answers {:ss :opts :tls}; unbind! undoes it."
  [port opts]
  (let [opts   (with-defaults opts)
        ;; parsed before binding, so a bad entry throws with no port taken
        opts   (try (assoc opts :plumeria.core/proxy-ranges (proxy/trusted-ranges (:trusted-proxies opts)))
                    (catch Throwable e
                      ;; tls/server doesn't hold an ACME stored pair yet (F.19)
                      ;; each free is guarded, so none can mask `e`
                      (doseq [p (:plumeria.core/acme-pairs opts)]
                        (try ((requiring-resolve 'plumeria.tls/free-ctx!) (:ctx p))
                             (catch Throwable _ nil)))
                      (throw e)))
        ;; certificates are loaded and checked before binding too (F.7); the
        ;; namespace loads only here, so plaintext never loads OpenSSL
        tls    (when (:tls opts)
                 ((requiring-resolve 'plumeria.tls/server)
                  (:tls opts) (cond-> {:on-error (fn [e] (connection/report! opts e))}
                                (get-in opts [:tls :acme])
                                (assoc :pairs (:plumeria.core/acme-pairs opts [])))))
        opts   (cond-> opts tls (assoc :plumeria.core/tls tls))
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
                  (hp/stop! (:plumeria.core/handler-pool opts))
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
        hpool  (hp/start (:plumeria.core/handler-pool opts))
        opts   (assoc opts :plumeria.core/file-pool pool :plumeria.core/handler-pool hpool)
        bound  (assoc bound :opts opts)
        server {:conns (atom {}) :stopping (atom false) :stats (connection/new-stats)}]
    (start-reaper! server opts)
    (swap! accepting inc)
    (accept-loop! ss {:ids (atom 0) :handler handler :opts opts :server server})
    {:port  (socket/bound-port ss)
     :host  (:host opts)
     :stats (stats-fn server)
     :handler-pool (:pool hpool)
     :stop  (stop-fn bound server pool)}))

(defn- bind-listeners!
  "Bind the server on `port` and, with :redirect-http `rd`, the plain
  listener; a failed second bind unbinds the first. Answers [main red]."
  [port opts rd]
  (let [main (bind-one! port opts)
        red  (when rd
               (try (bind-one! (get rd :port 80) (dissoc opts :tls :handler-ms :plumeria.core/handler-pool :plumeria.core/acme-pairs))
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
  then the TLS server. `acme` (F.19) is https/redirect-handler's :acme map or
  nil."
  [main-h red rd opts acme]
  (let [red-h (try (serve-one! red (https/redirect-handler
                                    (cond-> {:https-port (or (:https-port rd) (:port main-h))}
                                      acme (assoc :acme acme))))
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

;; ---- ACME (F.19) ------------------------------------------------------------
;; plumeria.acme and plumeria.acme.store need jolt-lang/crypto, so they are
;; reached only through requiring-resolve and only when :tls has :acme.

(def ^:private crypto-missing-message
  (str "plumeria: :acme needs jolt-lang/crypto on the classpath (add to your deps: "
       "jolt-lang/crypto {:git/url \"https://github.com/jolt-lang/crypto\" :git/tag \"v0.5.0\" "
       ":git/sha \"14626d0dd9638add6d3d906f4949bfdad1dca2e4\"})"))

(defn- missing-crypto?
  "Whether `e` or a cause is a FileNotFoundException for a jolt.crypto
  namespace. jolt wraps the load error of a nested require in a
  CompilerException, so the chain is walked."
  [e]
  (loop [x e n 0]
    (cond
      (or (nil? x) (> n 8)) false
      (and (instance? java.io.FileNotFoundException x)
           (str/includes? (str (ex-message x)) "jolt/crypto")) true
      :else (recur (ex-cause x) (inc n)))))

(defn- acme-fn
  "The var `sym` (loaded on demand) through `resolve-f`. A load that fails
  because a jolt.crypto namespace is missing throws the dependency message;
  any other failure propagates."
  [resolve-f sym]
  (try (resolve-f sym)
       (catch Throwable e
         (if (missing-crypto? e)
           (throw (ex-info crypto-missing-message {} e))
           (throw e)))))

(defn- check-acme-opts!
  "Before anything binds: :acme and a non-empty :certs together is an error."
  [opts]
  (when (and (some? (get-in opts [:tls :acme])) (seq (get-in opts [:tls :certs])))
    (throw (ex-info "plumeria: :acme can't be combined with :certs, give exactly one of the two" {}))))

(defn- prepare-acme!
  "Validate the :acme options, create the :dir (owned by `target` when there is
  one) and read what it holds, all before binding. Answers {:cfg :stored};
  the stored pair's context is freed when the :dir can't be made."
  [resolve-f opts rd target]
  (let [prepare (acme-fn resolve-f 'plumeria.acme/prepare)
        ensure! (acme-fn resolve-f 'plumeria.acme.store/ensure-dir!)
        {:keys [cfg stored] :as a} (prepare (:tls opts) {:redirect-http rd
                                                         :now-wall (System/currentTimeMillis)})]
    (try (ensure! (:dir cfg) (some-> target (select-keys [:uid :gid])))
         (catch Throwable e
           ;; guarded, so a failed free can't mask `e`
           (when-let [p (:pair stored)]
             (try ((requiring-resolve 'plumeria.tls/free-ctx!) (:ctx p)) (catch Throwable _ nil)))
           (throw (ex-info (str "plumeria: :acme can't use " (:dir cfg) ": " (ex-message e)) {} e))))
    a))

(defn- check-acme-dir!
  "After the privilege drop: the process must be able to write :dir, or every
  listener is unbound and startup fails naming it."
  [resolve-f {:keys [cfg]} bound]
  (when-let [problem ((acme-fn resolve-f 'plumeria.acme.store/writable-problem) (:dir cfg))]
    (run! unbind! bound)
    (throw (ex-info (str "plumeria: :acme can't use " (:dir cfg) ": " problem) {}))))

(defn- acme-handler-opts
  "https/redirect-handler's :acme map: the challenge atom, whether a
  certificate is serving, and how long port 80 asks a client to wait."
  [resolve-f main challenges status-box]
  (let [retry (acme-fn resolve-f 'plumeria.acme/retry-after-s)
        serving? (requiring-resolve 'plumeria.tls/serving?)]
    {:challenges challenges
     :serving? (fn [] (serving? (:tls main)))
     :retry-after-s (fn [] (if-let [st @status-box]
                             (retry (.getTime ^java.util.Date (:next-attempt (st)))
                                    (System/currentTimeMillis))
                             10))}))

(defn- start-acme!
  "Start the task beside the serving handle `h` and answer `h` with :acme-status,
  and a :stop that stops the task before the listeners. Reports why no
  certificate is being served, once. A throw stops the listeners."
  [resolve-f h main {:keys [cfg stored]} challenges status-box opts]
  (let [start! (acme-fn resolve-f 'plumeria.acme/start!)
        mopts  (:opts main)
        _      (when (:problem stored)
                 (connection/report! mopts {:type :acme-no-certificate :reason (:problem stored)}))
        task   (try (start! (cond-> {:cfg cfg :stored stored :tls (:tls main) :challenges challenges
                                     :on-error (fn [e] (connection/report! mopts e))}
                              ;; test seams, passed through when given
                              (:plumeria.acme/backoff-fn opts)
                              (assoc :plumeria.acme/backoff-fn (:plumeria.acme/backoff-fn opts))
                              (:plumeria.acme/decide-fn opts)
                              (assoc :plumeria.acme/decide-fn (:plumeria.acme/decide-fn opts))))
                    (catch Throwable e ((:stop h) 0) (throw e)))]
    (reset! status-box (:status task))
    (assoc h
           :acme-status (:status task)
           :stop (fn stop!
                   ([] (stop! (get opts :drain-ms DRAIN-MS)))
                   ([drain-ms] ((:stop task)) ((:stop h) drain-ms))))))

(defn- serve-bound!
  "After the drop: build the ACME handler options (when the redirect listener
  serves challenges), start the main listener, then the redirect one, then
  the ACME task. A throw before the task starts unbinds every listener."
  [handler opts resolve-f acme [main red :as listeners] rd]
  (let [bound      (filterv some? listeners)
        challenges (atom {})
        status-box (atom nil)
        ;; built before the main listener starts serving, so a throw here
        ;; leaves nothing accepting
        ah     (try (when (and acme red) (acme-handler-opts resolve-f main challenges status-box))
                    (catch Throwable e (run! unbind! bound) (throw e)))
        main-h (try (serve-one! main handler)
                    (catch Throwable e (run! unbind! bound) (throw e)))
        h      (if red
                 (serve-redirect! main-h red rd opts ah)
                 main-h)]
    (if acme
      (start-acme! resolve-f h main acme challenges status-box opts)
      h)))

(defn start-server!
  "Bind every listener, drop privileges, then serve (H.17). The listeners are
  the server on `port` and, when :redirect-http {:port p :https-port hp} is
  given (F.7), a plain-HTTP one answering every request with a 301 to https
  on `hp` (default: the TLS server's bound port). :run-as is resolved before
  anything binds; after the last bind the process becomes that user and the
  drop is checked, and only then does any accept loop start. A :run-as that
  can't work (not root, not already the target) throws before any bind. A
  throw at any point after a bind, serving included, closes every listener
  bound so far and frees the TLS contexts. :plumeria.core/drop-fn is a test seam, not API."
  [port handler opts]
  (let [rd         (:redirect-http opts)
        _          (when (and rd (not (:tls opts)))
                     (throw (ex-info "plumeria: :redirect-http needs :tls" {})))
        _          (check-acme-opts! opts)
        resolve-f  (get opts :plumeria.acme/resolver requiring-resolve)
        acme?      (some? (get-in opts [:tls :acme]))
        target     (some-> (:run-as opts) privileges/resolve-run-as)
        ;; not root and not already the target: say so before binding, not
        ;; with a bind error on 443 or a moment's bind elsewhere
        _          (some-> target privileges/assert-can-drop!)
        drop-f     (get opts :plumeria.core/drop-fn privileges/drop!)
        ;; A.3: checked before anything binds; the pool itself starts in serve-one!
        ;; (parsed before the ACME pair is loaded, so a bad option leaks nothing)
        parsed-hp  (hp/parse (:handler-pool opts))
        ;; A.2: nil or a positive integer, and not with :async?
        _          (check-handler-ms! opts)
        ;; F.19: validated, and the :dir made, before anything binds
        acme       (when acme? (prepare-acme! resolve-f opts rd target))
        opts       (cond-> (-> opts
                               (assoc :plumeria.core/handler-pool parsed-hp)
                               (dissoc :handler-pool :redirect-http :run-as :plumeria.core/drop-fn
                                       :plumeria.acme/resolver))
                     acme (assoc :plumeria.core/acme-pairs
                                 (if-let [p (:pair (:stored acme))] [p] [])))
        [main red] (bind-listeners! port opts rd)
        bound      (filterv some? [main red])]
    (drop-privileges! target drop-f main bound)
    (when acme (check-acme-dir! resolve-f acme bound))
    (serve-bound! handler opts resolve-f acme [main red] rd)))
