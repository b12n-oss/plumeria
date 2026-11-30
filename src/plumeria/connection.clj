(ns plumeria.connection
  "One connection: its fiber, the keep-alive loop, and each request as named
  steps (read the head, decide streamed or buffered, read the body, run the
  handler, answer). A rejection is data, written in one place. Also the two
  read clocks (the idle window and the request deadline, both deadlines on
  conn/now-ms), the write deadline's writer, the access-log meter, async
  handlers (F.13b) and streamed request bodies (F.12). plumeria.server
  accepts and registers connections; plumeria.write writes responses.

  The server's internal option keys keep plumeria.core's namespace
  (:plumeria.core/tls, :plumeria.core/file-pool, :plumeria.core/proxy-ranges)
  as does an async timeout's :plumeria.core/close?."
  (:require [plumeria.socket :as socket]
            [plumeria.conn :as conn]
            [plumeria.handler-pool :as hp]
            [plumeria.parse :as parse]
            [plumeria.proxy :as proxy]
            [plumeria.response :as response]
            [plumeria.write :as write]
            [jolt.fibers :as fib]))

;; F.12: at most this much of a streamed body the handler left unread is
;; drained before the connection can be reused.
(def ^:private ^:const STREAM-DRAIN-LIMIT 65536)

(defn report!
  "Hand `event` to the :on-error hook. A hook that throws is ignored, so it
  can never end a connection or the accept loop."
  [opts event]
  (when-let [f (:on-error opts)]
    (try (f event) (catch Exception _ nil))))

(defn- keep-alive?
  "Whether the connection may persist: HTTP/1.1 defaults keep unless Connection
  has a close token; HTTP/1.0 requires a keep-alive token. Connection is read as
  a token list (`tokens`, parse/analyze's :connection), so \"close, TE\"
  closes. Capped by :max-requests."
  [parsed tokens opts served]
  (and (< served (:max-requests opts))
       (cond (tokens "close") false
             (tokens "keep-alive") true
             :else (= (:protocol parsed) "HTTP/1.1"))))

;; ---- per-connection read window -------------------------------------------
;; Two clocks, enforced by conn/from-client's fill: until a request's first
;; bytes arrive the idle window applies (expiry closes silently); from the
;; first byte the request deadline applies to the rest of the head and the body
;; (expiry answers 408). Bytes of a pipelined next request already buffered
;; start the request clock at once.
(defn- arm-window! [window rdr opts]
  (let [now (conn/now-ms)]
    (reset! window {:idle-until (+ now (:idle-ms opts))
                    :request-ms (:request-ms opts)
                    :started-at (when (conn/buffered? rdr) now)})))
(defn- disarm-window! [window] (reset! window nil))
(defn- request-started? [window] (boolean (:started-at @window)))

;; ---- write deadline (H.12) ------------------------------------------------
;; jolt.socket writes have no timeout, so a peer that stops reading would park
;; a write forever once the kernel buffers fill. Writes go out in slices, each
;; stamping a deadline in the connection's registry entry, and one reaper fiber
;; per server closes a socket whose slice has run past it; closing wakes the
;; parked write, which then answers false. So :write-ms bounds a write that
;; makes no progress, not a long download: a whole-body deadline would cut off
;; a healthy but slow client fetching a large body. (Until jolt 0.8.22 the copy
;; into native memory was itself the bottleneck, one byte at a time at about
;; 4 MB/s; jolt#1318 made it one step, and a 32 MB GET over loopback takes
;; 0.03 s on 0.8.23, measured 2026-11-04.)

(defn- deadline-writer
  "A (fn [bytes]) that writes like socket/write! (true/false), write/WRITE-SLICE
  bytes at a time, with the connection's :write-until stamped for the reaper
  while each slice is written."
  [client {:keys [write-until]} write-ms & [on-sent]]
  (fn [^bytes bytes]
    (let [n (alength bytes)]
      (loop [off 0]
        (if (>= off n)
          true
          (let [len (min write/WRITE-SLICE (- n off))]
            (reset! write-until (+ (conn/now-ms) write-ms))
            (if (try (socket/write! client bytes off len)
                     (finally (reset! write-until nil)))
              (do (when on-sent (on-sent len))        ; only bytes that went out (F.18)
                  (recur (+ off len)))
              false)))))))

(def ^:private reject-text
  {400 "bad request" 408 "request timeout" 501 "not implemented"
   505 "http version not supported"})

;; Expect: 100-continue. The client holds its body until it sees this (curl
;; waits 1 s), so it goes out only when the body will actually be read.
(def ^:private continue-bytes (.getBytes "HTTP/1.1 100 Continue\r\n\r\n" "UTF-8"))

;; ---- the access log and stats (F.18) ----------------------------------------
;; Every response leaves through the connection's send!, so a counting wrapper
;; sees it all: its bytes, and its status from the status line (a 100 Continue
;; is skipped; a 101 is logged at once, since the socket then lives on). One
;; entry per response is written before the next request is read, and at the
;; end of the connection.

(defn- status-of ^long [^bytes b]
  (if (and (>= (alength b) 12) (= 72 (aget b 0)) (= 84 (aget b 1)) (= 84 (aget b 2))
           (= 80 (aget b 3)) (= 47 (aget b 4)))
    (let [d #(- (aget b %) 48)]
      (+ (* 100 (d 9)) (* 10 (d 10)) (d 11)))
    -1))

(defn new-stats []
  {:requests (atom 0) :websockets (atom 0)
   :responses (atom {:1xx 0 :2xx 0 :3xx 0 :4xx 0 :5xx 0})})

(defn- count-response!
  "Count a response with `status` into the server's stats."
  [stats status]
  (swap! (:requests stats) inc)
  (swap! (:responses stats) update
         (case (quot status 100) 1 :1xx 2 :2xx 3 :3xx 4 :4xx :5xx) (fnil inc 0)))

(defn- log-entry
  "The access-log entry for one response (see plumeria.log for the keys)."
  [{:keys [status bytes req t0]} client]
  (cond-> {:request-method (:request-method req) :uri (:uri req)
           :query-string (:query-string req) :protocol (:protocol req)
           :status status :bytes bytes
           :duration-ms (when t0 (- (conn/now-ms) t0))
           :remote-addr (or (:remote-addr req) (socket/remote-addr client))
           :user-agent (get-in req [:headers "user-agent"])
           :referer (get-in req [:headers "referer"])
           :time-ms (System/currentTimeMillis)}
    (= 101 status) (assoc :websocket? true)))

(defn- flush-log!
  "Write the entry for the response `meter` saw, if any, and reset it."
  [meter client opts {:keys [stats]}]
  (let [[seen _] (swap-vals! meter (constantly {:bytes 0}))]
    (when-let [status (:status seen)]
      (count-response! stats status)
      (when-let [f (:access-log opts)]
        (try (f (log-entry seen client))
             (catch Throwable _ nil))))))

(defn- metered
  "send! that counts into `meter` and takes the status from a status line."
  [send! meter on-101]
  (fn [^bytes b]
    (let [st (when (nil? (:status @meter)) (status-of b))]
      ;; the bytes are counted by the writer, slice by slice, as they go out
      (when (and st (>= st 101)) (swap! meter assoc :status st))
      (let [ok (send! b)]
        (when (= st 101) (on-101))
        ok))))

;; ---- the connection loop --------------------------------------------------
(defn- request-of
  "The Ring request map's head: the parse-head keys plus the socket-derived
  ones, rewritten from proxy headers when the peer is a trusted proxy (F.11).
  :body is the caller's. The port and peer are the connection's, read once
  in connection-ctx (P.5: 1.2 KB per request read each time)."
  [parsed {:keys [server-port remote-addr opts]}]
  (proxy/forwarded-request
   (assoc parsed
          :scheme      (if (:plumeria.core/tls opts) :https :http)
          :server-port server-port
          :server-name (parse/server-name (get-in parsed [:headers "host"]))
          :remote-addr remote-addr
          :plumeria/file-pool (:plumeria.core/file-pool opts))
   {:ranges (:plumeria.core/proxy-ranges opts)}))

(defn- report-dropped-headers!
  "Report each response header render-bytes will drop (H.11). A bad :headers
  is render-failed's to report, so a throw here is ignored."
  [report resp]
  (doseq [h (try (when (map? resp) (response/dropped-headers (:headers resp)))
                 (catch Exception _ nil))]
    (report :header-dropped {:header h})))

(defn- keep-connection?
  "Whether the connection stays open after `resp` (whose body is of `kind`).
  `body-keep?` false (a streamed body left unread or failed) forces close."
  [resp kind chunked? {:keys [parsed connection opts served stopping body-keep?]
                       :or {body-keep? true}}]
  (and body-keep?
       (not (:plumeria.core/close? resp))     ; an async timeout (F.13b)
       (not @stopping)            ; a draining server closes after this response
       ;; a File has a Content-Length, so it is not "streaming"; a stream
       ;; without chunked coding ends by closing (F.2b)
       (or chunked? (not (or (some? (:stream resp)) (= :stream kind))))
       (keep-alive? parsed connection opts (inc served))))

(defn- respond!
  "Write the handler's response `resp` to `req`, and answer whether the
  connection stays open for another request. `body-keep?` false (a streamed
  body left unread or failed) forces Connection: close."
  [send! req resp {:keys [parsed opts head? handler-pool] :as ropts}]
  (if (and (map? resp) (contains? resp :ring.websocket/listener))
    ;; a listener on a streamed request: a body means it isn't a handshake
    (do (write/write-resp! send! {:status 400 :body "bad request"} "close" head?) false)
    (let [report  (fn [type m] (report! opts (assoc m :type type :request req)))
          _       (report-dropped-headers! report resp)
          ;; only HTTP/1.1 has chunked coding
          chunked (= "HTTP/1.1" (:protocol parsed))
          kind    (response/body-kind (:body resp))
          keep    (keep-connection? resp kind chunked ropts)
          sent-ok (write/write-response! send! resp kind
                                   {:connection (if keep "keep-alive" "close") :head? head?
                                    :chunked? chunked :report report :pool (:plumeria.core/file-pool opts)
                                    :handler-pool handler-pool})]
      (and keep sent-ok))))

;; ---- async handlers (F.13b) -------------------------------------------------
(defn- as-ex
  "What an async raise is rethrown as: an Exception as is, anything else wrapped."
  [e]
  (if (instance? Exception e)
    e
    (ex-info "async handler raised" {:raised e} (when (instance? Throwable e) e))))

(defn- close-late-body!
  "Close the body of a response that came too late to be written."
  [resp]
  (when (map? resp)
    (try (response/close-body! (:body resp)) (catch Throwable _ nil))))

(defn- respond-fn
  "Ring's respond for one async call: delivers to `p`; a late response's body
  is closed."
  [p]
  (fn respond [resp]
    (when-not (deliver p {:resp resp}) (close-late-body! resp))
    nil))

(defn- raise-fn
  "Ring's raise for one async call: delivers to `p`; a late error is reported."
  [p req opts]
  (fn raise [e]
    (when-not (deliver p {:threw e})
      (report! opts {:type :handler-threw :throwable (as-ex e) :request req}))
    nil))

(defn- async-result
  "The response for the first answer `r`: rethrow a raise, 503 past the timeout."
  [r req opts]
  (cond
    (contains? r :fatal) (throw (:fatal r))
    (contains? r :threw) (throw (as-ex (:threw r)))
    (:timed-out r) (do (report! opts {:type :async-timeout :request req})
                       {:status 503 :body "service unavailable" :plumeria.core/close? true})
    :else (:resp r)))

(defn- invoke-async
  "Ring's (handler req respond raise), waiting (parked) for the first of respond
  and raise for at most :async-timeout-ms. With a `pool` (A.3) the call is
  started there and not waited for: the timeout still bounds the wait."
  [handler req opts pool]
  ;; only the first answer counts; a later one is still accounted for
  (let [p       (promise)
        respond (respond-fn p)
        raise   (raise-fn p req opts)]
    ;; on a pool nobody joins the call, so an Error from it is handed back
    ;; here (as :fatal) and rethrown, which closes the connection as inline
    (hp/spawn! pool #(try (handler req respond raise)
                          (catch Exception e (raise e))
                          (catch Throwable t (deliver p {:fatal t}))))
    (deref p (:async-timeout-ms opts) nil)
    (deliver p {:timed-out true})                ; first wins: a late answer is ignored
    (async-result @p req opts)))

;; A.2: the 503 for a killed handler carries ::timed-out; its writer gets no
;; handler pool, since the pool's call is over.
(defn- pool-after
  "`pool`, or nil when `resp` is the :handler-ms timeout answer."
  [resp pool]
  (when-not (and (map? resp) (::timed-out resp)) pool))

(defn- invoke-handler
  "Call `handler` on `req`: (handler req) normally, or with :async? Ring's
  (handler req respond raise), waiting (parked) for the first of respond and
  raise for at most :async-timeout-ms. A raise, or a throw from the call
  itself (an Exception raised, an Error rethrown as it is, also from a
  pool), is rethrown here so both modes report and answer it the same way.
  Past the timeout it answers 503 with :plumeria.core/close? (the connection closes) and
  reports :async-timeout; a later respond or raise is ignored. With a `pool`
  (A.3) the call runs there and this fiber parks until it ends. With
  :handler-ms (A.2, not :async?) the call runs on a fiber that is killed past
  the deadline: the answer is 503 with :plumeria.core/close? and a reported
  :handler-timeout, and a response that arrives late has its body closed."
  [handler req opts pool]
  (cond
    (:async? opts) (invoke-async handler req opts pool)
    (:handler-ms opts)
    (let [ms (:handler-ms opts)
          r  (hp/run-deadline pool #(handler req) ms close-late-body!)]
      (if (= ::hp/timed-out r)
        (do (report! opts {:type :handler-timeout :request req :handler-ms ms})
            {:status 503 :headers {"Content-Type" "text/plain; charset=utf-8"}
             :body "handler timed out" :plumeria.core/close? true
             ::timed-out true})
        (:value r)))
    pool (hp/run pool #(handler req))
    :else (handler req)))

;; ---- streamed request bodies (F.12) ----------------------------------------
(defn- stream-body?
  "Whether `req` (the request head, no :body) is streamed, per :stream-body. A
  predicate that throws is reported as :handler-threw and answers ::threw."
  [opts req]
  (let [p (:stream-body opts)]
    ;; ifn?, not fn?: a var (#'pred) is the usual way to pass a reloadable fn
    (try (cond (true? p) true (ifn? p) (boolean (p req)) :else false)
         (catch Exception e
           (report! opts {:type :handler-threw :throwable e :request req})
           ::threw))))

;; A failed read of a streamed body, when the handler lets it escape, answers
;; what the same failure answers on the buffered path.
(def ^:private failure-responses
  {:timeout            {:status 408 :body "request timeout"}
   :bad                {:status 400 :body "bad request"}
   :too-large          {:status 413 :body "payload too large"}
   :trailers-too-large {:status 431 :body "request header fields too large"}})

(defn- body-keep?
  "Whether the connection can read another request after a streamed body: read
  to its end, or what's left drained within STREAM-DRAIN-LIMIT. A failed read,
  or a 100 the client is still waiting for, means it can't."
  [body continue?]
  (let [{:keys [done? failure started?]} @(:state body)]
    (cond
      done? true
      failure false
      (and continue? (not started?)) false
      :else (conn/drain! body {:limit STREAM-DRAIN-LIMIT}))))

;; ---- one request, as steps -----------------------------------------------
;; A step answers a value to go on with, or a rejection: {::reject resp
;; ::head? h}, written with Connection: close, or :silent (close, write
;; nothing). A rejection at the head stage is written without head?, since
;; the method isn't known yet; one at the body stage with it.

(defn- reject [resp head?] {::reject resp ::head? head?})

(defn- rejected? [x]
  (or (= :silent x) (and (map? x) (contains? x ::reject))))

(defn- reject!
  "Write rejection `r` (nothing for :silent). Answers nil: the connection closes."
  [send! r]
  (when (map? r) (write/write-resp! send! (::reject r) "close" (::head? r)))
  nil)

(defn- respond-opts
  "respond!'s options for `request` on the connection `ctx`."
  [{:keys [opts stopping]} {:keys [parsed connection served head?]}]
  {:parsed parsed, :connection connection, :opts opts,
   :served served, :stopping stopping, :head? head?})

(defn- streamed-outcome
  "Run the handler on a streamed body (F.12): answers {:resp r} or {:threw e},
  plus :body (conn/body-stream's), :req and :continue?."
  [{:keys [window rdr send! handler opts]} {:keys [parsed framing req0]}]
  (let [continue? (parse/expects-continue? parsed)
        ;; :started-at marks the request as in flight, so the stop fn's
        ;; drain doesn't take it for an idle connection
        _         (reset! window {:read-ms (:body-read-ms opts) :started-at (conn/now-ms)})
        body      (conn/body-stream rdr framing
                                    {:max-body (:max-stream-body opts),
                                     :on-first-read #(when continue? (send! continue-bytes))})
        req       (assoc req0 :body (:stream body))
        pool      (volatile! nil)
        outcome   (try (vreset! pool (hp/pick (:plumeria.core/handler-pool opts) req))
                       {:resp (invoke-handler handler req opts @pool)}
                       (catch Exception e {:threw e})
                       (finally (conn/finish! body)))]
    (assoc outcome :body body :req req :continue? continue?
           :pool (pool-after (:resp outcome) @pool))))

(defn- streamed-reply
  "Answer a streamed request's `outcome`. Answers whether the connection stays open."
  [{:keys [send! window opts] :as ctx} {:keys [head?] :as request}
   {:keys [body req continue? threw resp pool]}]
  (let [failure (:failure @(:state body))]
    (cond
      (and threw (= failure :eof)) false                 ; the peer is gone
      (and threw failure) (reject! send! (reject (failure-responses failure) head?))
      :else
      (let [resp  (if threw
                    (do (report! opts {:type :handler-threw :throwable threw :request req})
                        {:status 500 :body "error"})
                    resp)
            ;; a timed-out async handler may still be reading the body on
            ;; its own thread: closing, not draining, keeps the reader single
            keep? (and (not (:plumeria.core/close? resp)) (body-keep? body continue?))]
        (disarm-window! window)
        (respond! send! req resp (assoc (respond-opts ctx request) :body-keep? keep? :handler-pool pool))))))

(defn- serve-streamed!
  "Run the handler on a streamed body (F.12) and write its response. Answers
  whether the connection stays open."
  [{:keys [send! opts] :as ctx} {:keys [framing head?] :as request}]
  (let [clen (:length framing)]
    (if (and clen (> clen (:max-stream-body opts)))
      (reject! send! (reject (:too-large failure-responses) head?))
      (streamed-reply ctx request (streamed-outcome ctx request)))))

(def ^:private head-failures
  {:bad-terminator {:status 400 :body "bad request"}
   :too-large      {:status 431 :body "request header fields too large"}})

(defn- head-rejection
  "The rejection for a read-head! keyword: :eof closes silently, :timeout is
  408 once a request has started (an idle connection closes silently)."
  [head window]
  (case head
    :eof :silent
    :timeout (if (request-started? window) (reject (:timeout failure-responses) false) :silent)
    (reject (head-failures head) false)))

(defn- analyzed-request
  "The request from parse/analyze's answer, or a rejection. The access log's
  :req is set before the framing check, so a rejected request still logs its
  request line (F.18)."
  [{parsed :request framing :framing connection :connection} {:keys [meter] :as ctx}]
  (if (nil? parsed)
    (reject {:status 400 :body "bad request"} false)
    (let [req0 (request-of parsed ctx)]
      (swap! meter assoc :req req0)
      (if-let [s (:reject framing)]
        (reject {:status s :body (reject-text s "bad request")} false)
        {:parsed parsed :framing framing :connection connection :req0 req0
         :head? (= :head (:request-method parsed))}))))

(defn- read-request
  "Read and analyze the next request head: answers the request
  {:parsed :framing :connection :req0 :head?} or a rejection."
  [{:keys [rdr window meter opts] :as ctx}]
  (let [head (conn/read-head! rdr (:max-head opts))]
    (swap! meter assoc :t0 (or (:started-at @window) (conn/now-ms)))
    (if (keyword? head)
      (head-rejection head window)
      ;; one pass over the head (P.3)
      (analyzed-request (parse/analyze (String. ^bytes head "UTF-8")) ctx))))

(defn- send-continue?
  "Whether a buffered body gets its 100 Continue: asked for, and the body will
  be read. A chunked body's size isn't known up front, so it always does (F.1)."
  [parsed framing opts]
  (let [clen (:length framing)]
    (and (parse/expects-continue? parsed)
         (or (:chunked framing)
             (and (pos? clen) (<= clen (:max-body opts)))))))

(defn- read-buffered-body
  "Read a request's whole body: answers its bytes, or a rejection."
  [{:keys [rdr window send! opts]} {:keys [parsed framing head?]}]
  (when (send-continue? parsed framing opts) (send! continue-bytes))
  (let [clen (:length framing)
        ;; the body shares the request deadline: no re-arm
        body (cond
               (:chunked framing) (conn/read-chunked! rdr (:max-body opts))
               (pos? clen) (conn/read-body! rdr clen (:max-body opts))
               :else (byte-array 0))]
    (disarm-window! window)          ; the request is in; the handler isn't timed
    (cond
      (= body :eof) :silent
      (keyword? body) (reject (failure-responses body) head?)
      :else body)))

(defn- run-handler
  "{:resp r :pool p}: the handler's response to `req` and the :handler-pool
  pool it ran on (nil inline). A throw, from the handler or from picking the
  pool, is reported and answered 500 with no pool."
  [{:keys [handler opts]} req]
  (try (let [pool (hp/pick (:plumeria.core/handler-pool opts) req)]
         (let [resp (invoke-handler handler req opts pool)]
           {:resp resp :pool (pool-after resp pool)}))
       (catch Exception e
         (report! opts {:type :handler-threw :throwable e :request req})
         {:resp {:status 500 :body "error"} :pool nil})))

(defn- upgrade!
  "F.6: 101 and the socket takes the connection (or 400/426 for a request that
  isn't a handshake); either way it closes after."
  [{:keys [rdr send! client window entry opts stopping server]} req resp]
  (let [open (:websockets (:stats server))]
    (try
      (swap! open inc)
      ((requiring-resolve 'plumeria.websocket/upgrade!)
       req resp
       {:rdr rdr :send! send! :client client :window window
        :ws-atom (:ws entry) :opts opts :stopping stopping
        :report (fn [e] (report! opts {:type :websocket-threw :throwable e :request req}))})
      (finally (swap! open dec)))))

(defn- answer!
  "Run the handler on `req` and answer it. Answers whether the connection stays open."
  [ctx request req]
  (let [{:keys [resp pool]} (run-handler ctx req)]
    (if (and (map? resp) (contains? resp :ring.websocket/listener))
      (do (upgrade! ctx req resp) false)
      (respond! (:send! ctx) req resp (assoc (respond-opts ctx request) :handler-pool pool)))))

(defn- serve-buffered!
  "Read the whole body, then answer. Answers whether the connection stays open."
  [ctx request]
  (let [body (read-buffered-body ctx request)]
    (if (rejected? body)
      (reject! (:send! ctx) body)
      (answer! ctx request (assoc (:req0 request) :body (java.io.ByteArrayInputStream. ^bytes body))))))

(defn- serve-request!
  "Serve one request on the connection `ctx`. Answers whether the connection
  stays open for another."
  [{:keys [send! opts] :as ctx} served]
  (let [request (read-request ctx)]
    (if (rejected? request)
      (reject! send! request)
      (let [{:keys [framing req0 head?]} request
            request (assoc request :served served)
            stream? (when (or (:chunked framing) (pos? (:length framing)))
                      (stream-body? opts req0))]
        (cond
          (= stream? ::threw) (reject! send! (reject {:status 500 :body "error"} head?))
          stream? (serve-streamed! ctx request)
          :else (serve-buffered! ctx request))))))

(defn- connection-ctx
  "The per-connection context the request steps share."
  [entry handler opts {:keys [stopping] :as server}]
  (let [{:keys [client window]} entry
        meter (atom {:bytes 0})
        ;; made before the try, so the finally can send a TLS close_notify
        ;; through it (bounded by :write-ms like any write)
        send! (metered (deadline-writer client entry (:write-ms opts)
                                        (fn [n] (swap! meter update :bytes + n)))
                       meter
                       #(flush-log! meter client opts server))]
    {:client client :entry entry :window window :send! send! :meter meter
     :handler handler :opts opts :server server :stopping stopping
     :server-port (socket/local-port client) :remote-addr (socket/remote-addr client)}))

(defn- serve-requests!
  "The keep-alive loop: one request after another until one says close."
  [{:keys [meter client window rdr opts server] :as ctx}]
  (loop [served 0]
    (flush-log! meter client opts server)
    (arm-window! window rdr opts)
    (when (serve-request! ctx served)
      (recur (inc served)))))

(defn- end-connection!
  "On every exit path: log the last response, say goodbye on a TLS connection
  that finished its handshake, close, free the SSL here on its own fiber, and
  leave the registry."
  [{:keys [client send! meter opts server]} id hs-ok?]
  (flush-log! meter client opts server)
  (when hs-ok?
    (when-let [b (socket/goodbye client)] (send! b)))
  (socket/close! client)
  (socket/release! client)
  (swap! (:conns server) dissoc id))

(defn serve-connection
  "Serve `entry`'s client on its own fiber. `entry` ({:client :window
  :write-until}) is the connection's registry entry under `id` in the
  server's :conns; the fiber removes it on the way out."
  [id entry {:keys [handler opts server]}]
  (fib/spawn
   (fn []
     (let [{:keys [client window] :as ctx} (connection-ctx entry handler opts server)
           tls    (:plumeria.core/tls opts)
           hs-ok? (volatile! (nil? tls))]
       (try
         (if-let [reason (when tls ((:handshake tls) client))]
           (report! opts {:type :tls-handshake-failed :reason reason
                          :remote-addr (socket/remote-addr client)})
           (let [rdr (conn/from-client client window)]
             (vreset! hs-ok? true)
             (serve-requests! (assoc ctx :rdr rdr))))
         (catch Exception e
           (report! opts {:type :connection-threw :throwable e
                          :remote-addr (socket/remote-addr client)}))
         ;; close on EVERY exit path, including an unanticipated throw from the
         ;; handler loop, so no path leaks the connection's socket
         (finally (end-connection! ctx id @hs-ok?)))))))
