(ns plumeria.write
  "Response writing: render a Ring response and send it through a
  connection's send! fn (a (fn [bytes]) answering true/false, see
  plumeria.connection's deadline writer). write-response! picks the writer by body
  kind: write-resp! for a buffered body, the chunked (or, for HTTP/1.0,
  close-delimited) stream writer for an InputStream, a seq or a :stream fn,
  and the file transfer for a java.io.File or response/file-range, whose
  bytes are read on the server's disk pool (F.15), never on the connection
  fiber. Every writer answers true only if the whole response went out, so
  the caller can decide keep-alive. No server state here: errors go to the
  `report` fn the caller passes."
  (:require [plumeria.handler-pool :as hp]
            [plumeria.response :as response]
            [clojure.core.async :as a]
            [jolt.fibers :as fib]))

(defn write-resp!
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

(defn- stream-chunks-here!
  "stream-chunks!'s body, on the calling fiber."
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

(defn- stream-chunks!
  "Run `stream-fn` with a write! closure that frames each call (a chunk, or
  raw bytes when not `chunked?`) and sends it, then the chunked terminator.
  Answers true only if every send succeeded and the stream didn't throw. With
  a `pool` (A.3: the request's :handler-pool) all of it runs there, the
  connection fiber parked until it ends; `send!` is safe from any fiber. A
  pool that can't take it (shut down) is a failed stream: :stream-threw."
  [send! stream-fn chunked? report pool]
  (if pool
    ;; stream-chunks-here! catches every Exception itself, so one here came
    ;; from the spawn
    (try (hp/run pool #(stream-chunks-here! send! stream-fn chunked? report))
         (catch Exception e (report :stream-threw {:throwable e}) false))
    (stream-chunks-here! send! stream-fn chunked? report)))

(defn- write-stream!
  "Write a streaming response: the header block, then (:stream resp) driven
  via a write! closure that chunk-encodes each call, then the terminator.
  Returns true only if every step succeeded — same true/false contract as
  write-resp!, consumed identically by the keep-alive gate in plumeria.connection.
  A HEAD request or a bodyless status writes the header block alone and never
  runs the stream fn. `opts`: {:connection :head? :chunked? :report
  :handler-pool}.

  With :chunked? false (an HTTP/1.0 client, F.2b) each write! goes out as
  raw bytes with no terminator, and the caller closes the connection to end
  the body. Such a client can't tell a stream cut short by a throw from a
  complete one; HTTP/1.0 has no way to say so."
  [send! resp {:keys [head? chunked? report handler-pool] :as opts}]
  (if-let [head (render-head-or-500 send! resp (if chunked? :chunked :close) opts)]
    (send-head! send! head (head-only? resp head?) #(stream-chunks! send! (:stream resp) chunked? report handler-pool))
    false))

;; Bytes per write slice (see the write deadline notes in plumeria.connection) and per
;; file read.
(def ^:const WRITE-SLICE 65536)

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

(defn- close-and-drain!
  "Close `ch` and take what's left. A put already parked on a full channel
  stays queued after close! (core.async, JVM and jolt >= 0.8.28) until a take
  consumes it, so without the drain a producer stopped mid-file parks forever
  with its file open. Once drained, its next put answers false and it stops."
  [ch]
  (a/close! ch)
  (loop [] (when (some? (a/poll! ch)) (recur))))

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
      ;; a closed, drained channel refuses the producer's next put, which stops it
      (try
        (if-let [head (render-head-or-500 send! resp n opts)]
          (send-head! send! head (head-only? resp head?) #(send-slices! send! ch extent report))
          false)
        (finally (close-and-drain! ch)))
      (do (write-resp! send! {:status 500 :body "error"} "close") false))))

(defn write-response!
  "Write `resp` by its body `kind` with the writer for it. `wopts`:
  {:connection :head? :chunked? :report :pool :handler-pool}. An InputStream body is closed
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
