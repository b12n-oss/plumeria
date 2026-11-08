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
            [plumeria.parse :as parse]
            [plumeria.privileges :as privileges]
            [plumeria.proxy :as proxy]
            [plumeria.response :as response]
            [clojure.string :as str]
            [clojure.core.async :as a]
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
(def ^:private ^:const STREAM-DRAIN-LIMIT 65536)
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

(defn- report!
  "Hand `event` to the :on-error hook. A hook that throws is ignored, so it
  can never end a connection or the accept loop."
  [opts event]
  (when-let [f (:on-error opts)]
    (try (f event) (catch Exception _ nil))))

(defn- write-resp!
  "Render `resp` with the given Connection value and write it with `send!` (a
  (fn [bytes]) answering true/false, see deadline-writer). Returns true only
  if it rendered normally AND the write succeeded; false if render threw (a
  500/close fallback was sent) OR the write failed — in either case the caller
  must NOT keep the connection alive. `head?` renders the answer to a HEAD
  request (headers only)."
  ([send! resp connection] (write-resp! send! resp connection false))
  ([send! resp connection head?] (write-resp! send! resp connection head? nil))
  ([send! resp connection head? report]
   (let [ok?  (atom true)
         wire (try (response/render-bytes resp connection head?)
                   (catch Exception e
                     (when report (report :render-failed {:throwable e}))
                     (reset! ok? false)
                     (response/render-bytes {:status 500 :body "error"} "close" false)))]
     (and (send! wire) @ok?))))

(defn- head-only?
  "Whether `resp` is written as its header block alone: the answer to a HEAD
  request, or a status that has no body."
  [resp head?]
  (or head? (response/bodyless-status? (or (:status resp) 200))))

(defn- render-head-or-500
  "The header block for `resp` (`length` as response/render-head takes it), or
  nil once rendering threw: that is reported as :render-failed and the
  500/close fallback goes out instead."
  [send! resp length {:keys [connection report]}]
  (try (response/render-head resp connection length)
       (catch Exception e
         (report :render-failed {:throwable e})
         (write-resp! send! {:status 500 :body "error"} "close")
         nil)))

(defn- send-head!
  "Send the rendered `head`, then, unless the response is `headers-only?`,
  call `body!` (a no-arg fn answering true/false). Answers whether every send
  succeeded."
  [send! ^String head headers-only? body!]
  (let [sent (send! (.getBytes head "UTF-8"))]
    (cond headers-only? sent
          (not sent) false
          :else (body!))))

(defn- unchunked-frame
  "An HTTP/1.0 stream write: the raw bytes, or nil for an empty write."
  [data]
  (let [b (response/data->bytes data)] (when (pos? (alength b)) b)))

(defn- stream-chunks!
  "Run `stream-fn` with a write! closure that frames each call (a chunk, or
  raw bytes when not `chunked?`) and sends it, then the chunked terminator.
  Answers true only if every send succeeded and the stream didn't throw."
  [send! stream-fn chunked? report]
  (let [ok?    (atom true)
        frame  (if chunked? response/chunk unchunked-frame)
        write! (fn [data]
                 (when-let [framed (frame data)]
                   (when-not (send! framed)
                     (reset! ok? false)
                     (throw (ex-info "stream write failed" {})))))]
    ;; a failed send already cleared ok? before throwing; anything else
    ;; thrown is the stream's own failure
    (try (stream-fn write!)
         (catch Exception e
           (when @ok? (report :stream-threw {:throwable e}))
           (reset! ok? false)))
    ;; `and` short-circuits: chunk-end is never attempted once ok? is false.
    ;; An unchunked (HTTP/1.0) stream has no terminator; the close ends it.
    (and @ok? (or (not chunked?) (send! response/chunk-end)))))

(defn- write-stream!
  "Write a streaming response: the header block, then (:stream resp) driven
  via a write! closure that chunk-encodes each call, then the terminator.
  Returns true only if every step succeeded — same true/false contract as
  write-resp!, consumed identically by the keep-alive gate in serve-connection.
  A HEAD request or a bodyless status writes the header block alone and never
  runs the stream fn. `opts`: {:connection :head? :chunked? :report}.

  With :chunked? false (an HTTP/1.0 client, F.2b) each write! goes out as
  raw bytes with no terminator, and the caller closes the connection to end
  the body. Such a client can't tell a stream cut short by a throw from a
  complete one; HTTP/1.0 has no way to say so."
  [send! resp {:keys [head? chunked? report] :as opts}]
  (if-let [head (render-head-or-500 send! resp (if chunked? :chunked :close) opts)]
    (send-head! send! head (head-only? resp head?) #(stream-chunks! send! (:stream resp) chunked? report))
    false))

;; Bytes per write slice (see the write deadline notes below) and per file read.
(def ^:private ^:const WRITE-SLICE 65536)

(defn- pump!
  "Send `n` bytes of `in` through `send!`, WRITE-SLICE at a time. Answers true
  once all `n` went out; false when a send fails, when `in` ends early (the
  Content-Length already promised more), or when a read throws an
  IOException (EIO, a vanished network mount), which is all
  FileInputStream.read throws. So a failed file read closes the connection
  like a failed write instead of escaping the connection fiber."
  ([send! in n] (pump! send! in n nil))
  ([send! ^java.io.InputStream in n on-read-error]
   (let [buf (byte-array WRITE-SLICE)]
     (loop [sent 0]
       (if (>= sent n)
         true
         (let [r (try (.read in buf 0 (int (min WRITE-SLICE (- n sent))))
                      (catch java.io.IOException e
                        (when on-read-error (on-read-error e))
                        -1))]
           (if (pos? r)
             (let [out (byte-array r)]
               (System/arraycopy buf 0 out 0 r)
               (and (send! out) (recur (+ sent r))))
             false)))))))

;; ---- File bodies on the disk pool (F.15) ----------------------------------
;; A File or file-range body is read on the server's disk pool, never on the
;; connection fiber: one producer fiber per transfer opens the file, seeks and
;; reads WRITE-SLICE slices into a channel of 2; the connection fiber writes
;; them. Measured 2026-11-06 (jolt v0.8.23-429): 32 MB through this handoff in
;; 13 ms, a promise per slice 20 ms. The producer never touches the socket, so
;; every byte still goes out through the connection's own writer.

(def ^:private open-files (atom 0))

(defn open-file-transfers
  "How many files the disk pool's producers hold open right now (for tests and
  leak checks; it returns to its start when every transfer has ended)."
  []
  @open-files)

(defn- read-slice
  "The one place a response file is read: up to `n` bytes of `in` into `buf`."
  [^java.io.InputStream in ^bytes buf n]
  (.read in buf 0 (int n)))

(defn- slice-of
  "The first `r` bytes of `buf`, as an array of their own."
  ^bytes [^bytes buf r]
  (let [out (byte-array r)]
    (System/arraycopy buf 0 out 0 r)
    out))

(defn- put-read!
  "Put what a read answered on `ch`: a slice of `buf` (answers whether the
  consumer took it), or ::short for 0 / {::failed e} for a throwable (false)."
  [ch buf r]
  (cond
    (instance? Throwable r) (do (a/>!! ch {::failed r}) false)
    (pos? r) (a/>!! ch (slice-of buf r))
    :else (do (a/>!! ch ::short) false)))

(defn- pump-slices!
  "Put `n` bytes of `in` on `ch`, WRITE-SLICE at a time; a short file puts
  ::short, a read error {::failed e}. Stops when the consumer refuses a put."
  [ch ^java.io.InputStream in n]
  (let [buf (byte-array WRITE-SLICE)]
    (loop [left n]
      (when (pos? left)
        (let [r (try (read-slice in buf (min WRITE-SLICE left))
                     (catch java.io.IOException e e))]
          (when (put-read! ch buf r) (recur (- left r))))))))

(defn- produce-slices!
  "The producer's body once `in` is open: seek to `offset`, put ::opened, then
  the slices. Closes `in` and the channel on every path."
  [ch ^java.io.InputStream in offset n]
  (swap! open-files inc)
  (try
    (when (pos? offset) (.skip in (long offset)))
    (when (a/>!! ch ::opened) (pump-slices! ch in n))
    (catch Exception e (a/>!! ch {::failed e}))
    (finally
      (try (.close in) (catch Exception _ nil))
      (swap! open-files dec)
      (a/close! ch))))

(defn- open-slices!
  "Start reading `n` bytes of `f` from `offset` on `pool`; answers a channel.
  Its first value is ::opened or {::failed throwable}; then byte arrays (each
  its own, at most WRITE-SLICE) until `n` bytes went, then it closes. A short
  file puts ::short, a read error {::failed e}. A put the consumer refuses
  (it closed the channel) stops the producer. The file is closed on every path."
  [pool ^java.io.File f offset n]
  (let [ch (a/chan 2)]
    (fib/spawn
     (fn []
       (let [in (try (java.io.FileInputStream. f) (catch Exception e e))]
         (if (instance? Throwable in)
           (do (a/>!! ch {::failed in}) (a/close! ch))
           (produce-slices! ch in offset n))))
     {:pool pool})
    ch))

(defn- file-extent
  "[file offset n] for a File or response/file-range body."
  [body]
  (if (response/file-range? body)
    [(:file body) (:offset body) (:length body)]
    [body 0 (.length ^java.io.File body)]))

(defn- open-file!
  "Start the transfer and wait for the file to open: answers the channel, or
  nil after reporting :file-failed (the channel, if any, closed)."
  [pool [f offset n] report]
  (let [ch    (try (open-slices! pool f offset n)
                   (catch Exception e (report :file-failed {:throwable e :file f}) nil))
        first (when ch (a/<!! ch))]
    (if (= ::opened first)
      ch
      (do (when (map? first) (report :file-failed {:throwable (::failed first) :file f}))
          (when ch (a/close! ch))
          nil))))

(defn- send-slices!
  "Send the `n` bytes the producer puts on `ch`. Answers true once all went;
  false on a failed send, a short file, or a read error (reported)."
  [send! ch [f _ n] report]
  (loop [sent 0]
    (if (>= sent n)
      true
      (let [v (a/<!! ch)]
        (cond
          (bytes? v) (and (send! v) (recur (+ sent (alength ^bytes v))))
          (map? v)   (do (report :file-failed {:throwable (::failed v) :file f}) false)
          :else      false)))))

(defn- write-file!
  "Write a response whose :body is a java.io.File or a response/file-range:
  the header block with the byte count as Content-Length (a File's length, or
  the range's :length), then those bytes (from the range's :offset), read on
  (:pool opts) (see open-slices!) and written through `send!`. A file that
  can't be opened gets the 500/close fallback and answers false. Answers true
  only if every send succeeded and the file held and could read every byte
  promised (a short or failed read leaves the response short, so the caller
  must close). A HEAD request or a bodyless status sends the head alone.
  `opts`: {:connection :head? :report :pool}."
  [send! resp {:keys [head? report pool] :as opts}]
  (let [[_ _ n :as extent] (file-extent (:body resp))]
    (if-let [ch (open-file! pool extent report)]
      ;; a closed channel refuses the producer's next put, which stops it
      (try
        (if-let [head (render-head-or-500 send! resp n opts)]
          (send-head! send! head (head-only? resp head?) #(send-slices! send! ch extent report))
          false)
        (finally (a/close! ch)))
      (do (write-resp! send! {:status 500 :body "error"} "close") false))))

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
  "A (fn [bytes]) that writes like socket/write! (true/false), WRITE-SLICE
  bytes at a time, with the connection's :write-until stamped for the reaper
  while each slice is written."
  [client {:keys [write-until]} write-ms & [on-sent]]
  (fn [^bytes bytes]
    (let [n (alength bytes)]
      (loop [off 0]
        (if (>= off n)
          true
          (let [len (min WRITE-SLICE (- n off))]
            (reset! write-until (+ (conn/now-ms) write-ms))
            (if (try (socket/write! client bytes off len)
                     (finally (reset! write-until nil)))
              (do (when on-sent (on-sent len))        ; only bytes that went out (F.18)
                  (recur (+ off len)))
              false)))))))

(defn- reap-overdue-writes! [conns opts]
  (let [now (conn/now-ms)]
    (doseq [{:keys [client write-until]} (vals @conns)]
      (when-let [t @write-until]
        (when (> now t)
          ;; cleared here so the next tick doesn't report the same write again
          (reset! write-until nil)
          (report! opts {:type :write-timeout :remote-addr (socket/remote-addr client)})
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

(defn- new-stats []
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
  :body is the caller's."
  [parsed client opts]
  (proxy/forwarded-request
   (assoc parsed
          :scheme      (if (::tls opts) :https :http)
          :server-port (socket/local-port client)
          :server-name (parse/server-name (get-in parsed [:headers "host"]))
          :remote-addr (socket/remote-addr client)
          :plumeria/file-pool (::file-pool opts))
   {:ranges (::proxy-ranges opts)}))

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
       (not (::close? resp))     ; an async timeout (F.13b)
       (not @stopping)            ; a draining server closes after this response
       ;; a File has a Content-Length, so it is not "streaming"; a stream
       ;; without chunked coding ends by closing (F.2b)
       (or chunked? (not (or (some? (:stream resp)) (= :stream kind))))
       (keep-alive? parsed connection opts (inc served))))

(defn- write-response!
  "Write `resp` by its body `kind` with the writer for it. `wopts`:
  {:connection :head? :chunked? :report :pool}. An InputStream body is closed
  on every path (HEAD, 204, failure)."
  [send! resp kind {:keys [connection head? report] :as wopts}]
  (let [body (:body resp)]
    (try
      (cond
        (:stream resp)   (write-stream! send! resp wopts)
        (= :stream kind) (write-stream! send! (assoc resp :stream (response/body-writer body)) wopts)
        (= :file kind)   (write-file! send! resp wopts)
        :else            (write-resp! send! resp connection head? report))
      (finally (response/close-body! body)))))

(defn- respond!
  "Write the handler's response `resp` to `req`, and answer whether the
  connection stays open for another request. `body-keep?` false (a streamed
  body left unread or failed) forces Connection: close."
  [send! req resp {:keys [parsed opts head?] :as ropts}]
  (if (and (map? resp) (contains? resp :ring.websocket/listener))
    ;; a listener on a streamed request: a body means it isn't a handshake
    (do (write-resp! send! {:status 400 :body "bad request"} "close" head?) false)
    (let [report  (fn [type m] (report! opts (assoc m :type type :request req)))
          _       (report-dropped-headers! report resp)
          ;; only HTTP/1.1 has chunked coding
          chunked (= "HTTP/1.1" (:protocol parsed))
          kind    (response/body-kind (:body resp))
          keep    (keep-connection? resp kind chunked ropts)
          sent-ok (write-response! send! resp kind
                                   {:connection (if keep "keep-alive" "close") :head? head?
                                    :chunked? chunked :report report :pool (::file-pool opts)})]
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
    (contains? r :threw) (throw (as-ex (:threw r)))
    (:timed-out r) (do (report! opts {:type :async-timeout :request req})
                       {:status 503 :body "service unavailable" ::close? true})
    :else (:resp r)))

(defn- invoke-async
  "Ring's (handler req respond raise), waiting (parked) for the first of respond
  and raise for at most :async-timeout-ms."
  [handler req opts]
  ;; only the first answer counts; a later one is still accounted for
  (let [p       (promise)
        respond (respond-fn p)
        raise   (raise-fn p req opts)]
    (try (handler req respond raise)
         (catch Exception e (raise e)))
    (deref p (:async-timeout-ms opts) nil)
    (deliver p {:timed-out true})                ; first wins: a late answer is ignored
    (async-result @p req opts)))

(defn- invoke-handler
  "Call `handler` on `req`: (handler req) normally, or with :async? Ring's
  (handler req respond raise), waiting (parked) for the first of respond and
  raise for at most :async-timeout-ms. A raise, or a throw from the call
  itself, is rethrown here so both modes report and answer it the same way.
  Past the timeout it answers 503 with ::close? (the connection closes) and
  reports :async-timeout; a later respond or raise is ignored."
  [handler req opts]
  (if (:async? opts)
    (invoke-async handler req opts)
    (handler req)))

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
  (when (map? r) (write-resp! send! (::reject r) "close" (::head? r)))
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
        outcome   (try {:resp (invoke-handler handler req opts)}
                       (catch Exception e {:threw e})
                       (finally (conn/finish! body)))]
    (assoc outcome :body body :req req :continue? continue?)))

(defn- streamed-reply
  "Answer a streamed request's `outcome`. Answers whether the connection stays open."
  [{:keys [send! window opts] :as ctx} {:keys [head?] :as request}
   {:keys [body req continue? threw resp]}]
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
            keep? (and (not (::close? resp)) (body-keep? body continue?))]
        (disarm-window! window)
        (respond! send! req resp (assoc (respond-opts ctx request) :body-keep? keep?))))))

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
  [{parsed :request framing :framing connection :connection} {:keys [meter client opts]}]
  (if (nil? parsed)
    (reject {:status 400 :body "bad request"} false)
    (let [req0 (request-of parsed client opts)]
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
  "The handler's response to `req`; a throw is reported and answered 500."
  [{:keys [handler opts]} req]
  (try (invoke-handler handler req opts)
       (catch Exception e
         (report! opts {:type :handler-threw :throwable e :request req})
         {:status 500 :body "error"})))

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
  (let [resp (run-handler ctx req)]
    (if (and (map? resp) (contains? resp :ring.websocket/listener))
      (do (upgrade! ctx req resp) false)
      (respond! (:send! ctx) req resp (respond-opts ctx request)))))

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
     :handler handler :opts opts :server server :stopping stopping}))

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

(defn- serve-connection
  "Serve `entry`'s client on its own fiber. `entry` ({:client :window
  :write-until}) is the connection's registry entry under `id` in the
  server's :conns; the fiber removes it on the way out."
  [id entry {:keys [handler opts server]}]
  (fib/spawn
   (fn []
     (let [{:keys [client window] :as ctx} (connection-ctx entry handler opts server)
           tls    (::tls opts)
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
      (try (serve-connection id entry acceptor)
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
                  (:tls opts) {:on-error (fn [e] (report! opts e))}))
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
             (do (report! opts {:type :accept-failed :backoff-ms backoff})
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
        server {:conns (atom {}) :stopping (atom false) :stats (new-stats)}]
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
