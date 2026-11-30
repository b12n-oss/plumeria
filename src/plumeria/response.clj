(ns plumeria.response
  "Pure HTTP/1.1 response renderer. Data in, wire string/bytes out — no I/O.

  render emits a complete response (headers + body) with a correct (UTF-8
  byte-count) Content-Length. render-head emits just the status line + headers
  for a response whose body is written separately: a STREAMING one
  (Transfer-Encoding: chunked in place of Content-Length, or no framing header
  for an HTTP/1.0 client, whose body ends when the connection closes) or a
  File (Content-Length from its size) — paired with chunk (wire-encode one chunk of a
  chunked-transfer body) and chunk-end (the terminating zero-length chunk) for
  a handler that writes its body incrementally via plumeria.write's
  :stream mechanism. Both render and render-head take the framework-chosen
  Connection value (\"close\" or \"keep-alive\", passed in by the caller —
  plumeria.connection decides keep-alive vs close per HTTP/1.1 rules); header
  names are lower-cased (valid — HTTP header names are case-insensitive), a
  header whose name isn't a token or whose value holds CR, LF or NUL is dropped
  (no response splitting), and framework framing headers
  (content-length/transfer-encoding, connection) always WIN over user-supplied
  headers. The body kind (see body-kind) picks the writer: a byte[] is sent as
  is, a String or any other value via the UTF-8 of its str, a File or an
  InputStream is read in slices, and a sequential body is sent chunk by chunk.
  The json helper encodes a value via plumeria.json and sets
  Content-Type: application/json; the sse helper wraps :stream to frame
  Server-Sent Events (Content-Type: text/event-stream)."
  ;; chunk is this ns's chunk encoder; jolt >= 0.8.26 warns when a def
  ;; shadows a referred clojure.core var, as the JVM does
  (:refer-clojure :exclude [chunk])
  (:require [clojure.string :as str]
            [plumeria.json :as json]
            [plumeria.parse :as parse]))

(def ^:private reasons
  {100 "Continue" 101 "Switching Protocols"
   200 "OK" 201 "Created" 202 "Accepted" 204 "No Content"
   301 "Moved Permanently" 302 "Found" 303 "See Other" 304 "Not Modified"
   307 "Temporary Redirect" 308 "Permanent Redirect"
   400 "Bad Request" 401 "Unauthorized" 403 "Forbidden" 404 "Not Found"
   405 "Method Not Allowed" 408 "Request Timeout" 409 "Conflict"
   413 "Payload Too Large" 415 "Unsupported Media Type" 429 "Too Many Requests"
   431 "Request Header Fields Too Large"
   500 "Internal Server Error" 501 "Not Implemented" 502 "Bad Gateway"
   503 "Service Unavailable" 504 "Gateway Timeout" 505 "HTTP Version Not Supported"})

(defn- status-line
  "The status line for `status`. A status with no known reason phrase gets an
  empty one (RFC 9112 §4 allows it) rather than a misleading \"OK\"."
  [status]
  (str "HTTP/1.1 " status " " (get reasons status "") "\r\n"))

;; the status line of every status with a reason phrase, built once (P.3)
(def ^:private status-lines
  (into {} (map (fn [s] [s (status-line s)])) (keys reasons)))


(defn- ascii-token? [^String s]
  (let [n (.length s)]
    (and (pos? n)
         (loop [i 0]
           (or (= i n)
               (let [c (.charAt s i)]
                 (and (< (int c) 128) (parse/tchar? c) (recur (inc i)))))))))

(defn- safe-value? [^String v]
  (let [n (.length v)]
    (loop [i 0]
      (or (= i n)
          (let [c (int (.charAt v i))]
            (and (or (>= c 32) (= c 9)) (not= c 127) (recur (inc i))))))))

(defn- safe-header?
  "Whether a response header can go on the wire as given: the name a token
  (RFC 9110 §5.1) and the value free of control characters other than HTAB
  (§5.5). CR and LF could split the response (H.11), so render drops such a
  header, as Igropyr's header-safe? does."
  [[^String k ^String v]]
  (and (ascii-token? k) (safe-value? v)))

(declare dropped-headers-slow)

(defn- surely-safe?
  "True when header `k` `v` is certainly kept whole: an ASCII token name (its
  lower-casing is a token too) and every value line safe, checked in place.
  False means look closer (a non-ASCII name can lower-case into a token)."
  [k v]
  (and (ascii-token? (if (keyword? k) (name k) (str k)))
       (if (sequential? v)
         (every? (fn [x] (safe-value? (str x))) v)
         (safe-value? (str v)))))

(defn dropped-headers
  "Lower-cased names of the headers in a handler's `headers` that render drops
  at least one line of, because safe-header? refuses it (H.11). Names only: a
  refused value may hold anything, CR and LF included."
  [headers]
  ;; every response runs this; checking in place first skips the lower-casing
  ;; and the pairs when every header is plainly safe (P.5)
  (if (every? (fn [[k v]] (surely-safe? k v)) headers)
    []
    (dropped-headers-slow headers)))

(defn- dropped-headers-slow
  "dropped-headers for headers surely-safe? couldn't vouch for."
  [headers]
  (let [unsafe (fn [[k v]]
                 (let [lc (str/lower-case (if (keyword? k) (name k) (str k)))]
                   (when-not (every? (fn [x] (safe-header? [lc (str x)])) (if (sequential? v) v [v]))
                     lc)))]
    ;; every response runs this (respond! reports each drop), and almost every
    ;; response drops nothing: answer [] without building the list (P.3)
    (if (every? (fn [kv] (nil? (unsafe kv))) headers)
      []
      (vec (distinct (keep unsafe headers))))))

(def ^:private framing-names #{"content-length" "transfer-encoding" "connection"})

(defn- header-pairs
  "The handler's :headers as a vector of [lower-cased-name value-string] pairs,
  minus any pair safe-header? refuses. A keyword name is used by its name and
  values go through str first, so a number is fine. A sequential value is
  several lines of the same header, one pair per element, in order, each
  checked on its own. Names differing only by case are one header: a later
  entry with the same lower-cased name replaces an earlier one, as long as it
  kept at least one safe line."
  [headers]
  ;; reduce into a transient map is what (into {} pairs) did: the same
  ;; iteration order, and a later lower-cased duplicate replaces the earlier one
  ;; in place (P.3: the lazy keep/map/vals/cat chain cost 2 us for one header)
  (let [lines-of (fn [k v]
                   (let [lc (str/lower-case (if (keyword? k) (name k) (str k)))]
                     [lc (if (sequential? v)
                           (into [] (comp (map (fn [x] [lc (str x)])) (filter safe-header?)) v)
                           (let [pair [lc (str v)]] (if (safe-header? pair) [pair] [])))]))]
    (cond
      (empty? headers) []
      (= 1 (count headers))
      (let [[k v] (first headers)] (second (lines-of k v)))
      :else
      (let [m (persistent!
               (reduce (fn [m [k v]]
                            (let [[lc lines] (lines-of k v)]
                              (if (seq lines) (assoc! m lc lines) m)))
                          (transient {})
                          headers))]
        (into [] cat (vals m))))))

(defn- user-headers
  "header-pairs without the framework's framing names (content-length,
  transfer-encoding, connection): the renderer supplies those itself."
  [headers]
  (let [ps (header-pairs headers)]
    (if (some (fn [[k _]] (contains? framing-names k)) ps)
      (into [] (remove (fn [[k _]] (contains? framing-names k))) ps)
      ps)))

(defn bodyless-status?
  "True for a status whose response never has a body (RFC 9110 §15): any 1xx,
  204 and 304. Such a response carries no Content-Length or Transfer-Encoding
  either, and anything a handler put in :body is dropped."
  [status]
  (or (<= 100 status 199) (= 204 status) (= 304 status)))

(defn- head-string
  "Status line, the user's header pairs, the framework's `framing-pairs`, the
  Connection header, and the blank line."
  [status headers framing-pairs connection]
  (let [sb   (StringBuilder. 160)
        line (fn [k v] (-> sb (.append (str k)) (.append ": ") (.append (str v)) (.append "\r\n")))]
    (.append sb ^String (or (get status-lines status) (status-line status)))
    (doseq [[k v] (user-headers headers)] (line k v))
    (line "connection" connection)
    (doseq [[k v] framing-pairs] (line k v))
    (.append sb "\r\n")
    (.toString sb)))

(defn render-head
  "Status line + header block ending in the blank line, no body, for a
  response `resp` (a map with :status and optional :headers). Framework
  framing wins over the handler's headers. `framing` says how the body is
  delimited: :chunked (default) sends Transfer-Encoding: chunked, :close sends
  no framing header (an HTTP/1.0 client; closing the connection ends the body,
  so the caller must pass \"close\"), and a non-negative integer sends it as
  Content-Length. A bodyless status gets no framing header whatever `framing`
  says."
  ([resp connection] (render-head resp connection :chunked))
  ([resp connection framing]
   (let [{:keys [status headers]} resp
         status (or status 200)]
     (when-not (or (#{:chunked :close} framing) (and (integer? framing) (not (neg? framing))))
       (throw (ex-info (str "render-head framing must be :chunked, :close or a non-negative integer, got "
                            (pr-str framing))
                       {:framing framing})))
     (head-string status headers
                  (cond
                    (bodyless-status? status) []
                    (= :chunked framing)      [["transfer-encoding" "chunked"]]
                    (= :close framing)        []
                    :else                     [["content-length" (str framing)]])
                  connection))))

;; Kept as one function: every buffered response runs it. With the body
;; conversion and the framing pairs in helpers it measured median 2.308 us
;; against 2.217 for this form (+4.1%); with only the body conversion in a
;; helper, 2.340 against 2.236 (+4.7%). Alternating, 6 rounds of 5x200k calls
;; each, 2026-12-01, load 3.1-5.7. Both runs also had the safe-header? change
;; (ascii-token? and safe-value?) in the tree, which measured +0.9% alone
;; (2.252 against 2.232, 8 rounds, load 3.6-4.7), so the helpers' own share is
;; about 3-4%.
#_:jolt-metrics/ignore
(defn render-bytes
  "Render `resp` (a map or bare string body) to the bytes of an HTTP/1.1
  response with a buffered body. `connection` is the framework-controlled
  Connection header value (\"close\" | \"keep-alive\"); it always wins over a
  user header. A nil body is empty, a byte[] goes out as is, anything else as
  the UTF-8 of its str. `head?` renders the answer to a HEAD request: the same
  headers, Content-Length included, and no body. A HEAD handler that skips
  building the body can give the length itself: with an empty body, its own
  Content-Length is kept. A bodyless status (see bodyless-status?) gets no body
  and no Content-Length."
  [resp connection head?]
  (let [{:keys [status headers body]} (if (string? resp) {:status 200 :body resp} resp)
        status   (or status 200)
        body     (cond (nil? body) (byte-array 0)
                       (bytes? body) body
                       :else (.getBytes (str body) "UTF-8"))
        no-body? (bodyless-status? status)
        n        (alength body)
        user-cl  (when (and head? (zero? n))
                   (some (fn [[k v]] (when (= k "content-length") v)) (header-pairs headers)))
        head     (.getBytes (head-string status headers
                                         (cond
                                           no-body? []
                                           user-cl  [["content-length" user-cl]]
                                           :else    [["content-length" (str n)]])
                                         connection)
                            "UTF-8")]
    (if (or head? no-body? (zero? n))
      head
      (let [out (byte-array (+ (alength head) n))]
        (System/arraycopy head 0 out 0 (alength head))
        (System/arraycopy body 0 out (alength head) n)
        out))))

(defn render
  "Render `resp` to an HTTP/1.1 response string: render-bytes decoded as
  UTF-8. Arities: (render resp), (render resp connection) and
  (render resp connection head?), defaulting to \"close\" and false."
  ([resp] (render resp "close"))
  ([resp connection] (render resp connection false))
  ([resp connection head?]
   (String. (render-bytes resp connection head?) "UTF-8")))

(defrecord FileRange [file offset length])

(defn file-range
  "A response body of `length` bytes of `file` from byte `offset` (F.15): core
  sends exactly those bytes with that Content-Length, read on the server's disk
  pool like a whole File. Throws IllegalArgumentException unless `file` is a
  java.io.File and `offset` and `length` are non-negative integers."
  [file offset length]
  (when-not (instance? java.io.File file)
    (throw (IllegalArgumentException. "file-range: file must be a java.io.File")))
  (when-not (and (integer? offset) (integer? length) (>= offset 0) (>= length 0))
    (throw (IllegalArgumentException. "file-range: offset and length must be non-negative integers")))
  (->FileRange file (long offset) (long length)))

(defn file-range? "True for a body made by file-range." [x] (instance? FileRange x))

(defn body-kind
  "How a response body is written: :file for a java.io.File or a file-range,
  :stream for an InputStream or a sequential (chunks), :buffered for anything
  else (nil, String, byte[], numbers, maps)."
  [body]
  (cond
    ;; the common bodies first: instance? costs ~0.25 us each in jolt (P.5)
    (or (nil? body) (string? body) (bytes? body)) :buffered
    (instance? java.io.File body)        :file
    (instance? FileRange body)           :file
    (instance? java.io.InputStream body) :stream
    (sequential? body)                   :stream
    :else                                :buffered))

(defn data->bytes
  "`data` as bytes: a byte[] as is, anything else the UTF-8 of its str."
  [data]
  (if (bytes? data) data (.getBytes (str data) "UTF-8")))

(defn respond-with
  "Call RESPOND with the value of (f), or RAISE with what f throws. RESPOND
  runs outside the try, so an error it throws is not sent to RAISE."
  [f respond raise]
  (let [out (try {:ok (f)} (catch Throwable e {:err e}))]
    (if (contains? out :err) (raise (:err out)) (respond (:ok out)))))

(defn close-body!
  "Close `body` if it is an InputStream; a no-op for anything else. Never
  throws. Answers nil."
  [body]
  (when (and (not (or (nil? body) (string? body) (bytes? body)))
             (instance? java.io.InputStream body))
    (try (.close ^java.io.InputStream body) (catch Exception _ nil)))
  nil)

(defn body-writer
  "A (fn [write!] ...) that sends a :stream body through `write!`. An
  InputStream is read in 65536-byte buffers, each read's bytes (copied to an
  array of exactly the count read) going to write!, and is closed in a
  finally. A sequential body calls write! once per element."
  [body]
  (if (instance? java.io.InputStream body)
    (fn [write!]
      (try
        (let [buf (byte-array 65536)]
          (loop []
            (let [n (.read ^java.io.InputStream body buf)]
              (when (pos? n)
                (let [out (byte-array n)]
                  (System/arraycopy buf 0 out 0 n)
                  (write! out))
                (recur)))))
        (finally (close-body! body))))
    (fn [write!] (doseq [x body] (write! x)))))

(defn json
  "A JSON response encoding `data` (default status 200): sets
  Content-Type: application/json and the encoded body."
  ([data] (json 200 data))
  ([status data]
   {:status status
    :headers {"Content-Type" "application/json"}
    :body (json/encode data)}))

;; ---- chunked transfer-encoding (streaming responses) ----

(defn- int->hex
  "n (a non-negative int) as a lowercase hex string, no leading zeros."
  [n]
  (if (zero? n)
    "0"
    (loop [n n acc '()]
      (if (zero? n)
        (apply str acc)
        (recur (quot n 16) (cons (nth "0123456789abcdef" (rem n 16)) acc))))))

(defn chunk
  "Wire-encode one chunk of a chunked-transfer-encoded body: hex-size CRLF,
  the bytes of `data` (data->bytes: a byte[] as is, else the UTF-8 of its str),
  CRLF. Returns nil for empty data — NOT a zero-length chunk. A zero-length
  chunk IS the wire's end-of-body terminator (see chunk-end); emitting one
  mid-stream would end the body early while the connection keeps writing after
  it, corrupting the framing for whatever comes next."
  [data]
  (let [body (data->bytes data)
        n    (alength body)]
    (when (pos? n)
      (let [size (.getBytes (str (int->hex n) "\r\n") "UTF-8")
            crlf (.getBytes "\r\n" "UTF-8")
            out  (byte-array (+ (alength size) n (alength crlf)))]
        (System/arraycopy size 0 out 0 (alength size))
        (System/arraycopy body 0 out (alength size) n)
        (System/arraycopy crlf 0 out (+ (alength size) n) (alength crlf))
        out))))

(def chunk-end
  "The terminating chunk for a chunked-transfer body: a bare 0\\r\\n\\r\\n, no
  trailer fields."
  (.getBytes "0\r\n\r\n" "UTF-8"))

;; ---- Server-Sent Events (a thin helper over :stream) ----

(defn- sse-frame
  "Format one SSE event map ({:data ... :event :id :retry}, only :data
  required) into wire text: optional event:/id:/retry: lines, then one data:
  line per \\n-split segment of :data (a multi-line payload needs one data:
  line each per the SSE spec), then the blank-line terminator the spec
  requires between events."
  [{:keys [data event id retry]}]
  (str (when event (str "event: " event "\n"))
       (when id    (str "id: " id "\n"))
       (when retry (str "retry: " retry "\n"))
       (apply str (map (fn [line] (str "data: " line "\n")) (str/split (str data) #"\n" -1)))
       "\n"))

(defn sse
  "A streaming SSE (text/event-stream) response. stream-fn is (fn [send!] ...);
  send! takes an event map {:data ... :event :id :retry} (only :data required)
  and writes one SSE-framed event immediately. Sets Content-Type:
  text/event-stream and Cache-Control: no-cache."
  [stream-fn]
  {:status 200
   :headers {"Content-Type" "text/event-stream" "Cache-Control" "no-cache"}
   :stream (fn [write!] (stream-fn (fn [event] (write! (sse-frame event)))))})
