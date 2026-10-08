(ns plumeria.response
  "Pure HTTP/1.1 response renderer. Data in, wire string/bytes out — no I/O.

  render emits a complete response (headers + body) with a correct (UTF-8
  byte-count) Content-Length. render-head emits just the status line + headers
  for a STREAMING response (Transfer-Encoding: chunked in place of
  Content-Length, or no framing header for an HTTP/1.0 client, whose body
  ends when the connection closes) — paired with chunk (wire-encode one chunk of a
  chunked-transfer body) and chunk-end (the terminating zero-length chunk) for
  a handler that writes its body incrementally via plumeria.core's
  :stream mechanism. Both render and render-head take the framework-chosen
  Connection value (\"close\" or \"keep-alive\", passed in by the caller —
  plumeria.core decides keep-alive vs close per HTTP/1.1 rules); header
  names are lower-cased (valid — HTTP header names are case-insensitive), a
  header whose name isn't a token or whose value holds CR, LF or NUL is dropped
  (no response splitting), and framework framing headers
  (content-length/transfer-encoding, connection) always WIN over user-supplied
  headers. A non-string body is coerced via str.
  The json helper encodes a value via plumeria.json and sets
  Content-Type: application/json; the sse helper wraps :stream to frame
  Server-Sent Events (Content-Type: text/event-stream)."
  (:require [clojure.string :as str]
            [plumeria.json :as json]))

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

(def ^:private field-name-re #"[!#$%&'*+\-.^_`|~0-9A-Za-z]+")

(defn- safe-header?
  "Whether a response header can go on the wire as given: the name a token
  (RFC 9110 §5.1) and the value free of control characters other than HTAB
  (§5.5). CR and LF could split the response (H.11), so render drops such a
  header, as Igropyr's header-safe? does."
  [[k v]]
  (and (re-matches field-name-re k)
       (not (some (fn [ch] (let [c (int ch)] (or (and (< c 32) (not= c 9)) (= c 127)))) v))))

(defn- user-headers
  "The handler's :headers as {lower-cased-name string-value}, minus any header
  safe-header? refuses. A keyword name is used by its name, and values go
  through str first, so a number is fine."
  [headers]
  (into {} (comp (map (fn [[k v]] [(str/lower-case (if (keyword? k) (name k) (str k))) (str v)]))
                 (filter safe-header?))
        (or headers {})))

(defn bodyless-status?
  "True for a status whose response never has a body (RFC 9110 §15): any 1xx,
  204 and 304. Such a response carries no Content-Length or Transfer-Encoding
  either, and anything a handler put in :body is dropped."
  [status]
  (or (<= 100 status 199) (= 204 status) (= 304 status)))

(defn render-head
  "Status line + header block ending in the blank line, no body, for a
  streaming response `resp` (a map with :status and optional :headers). Same
  framework-framing-wins behavior as render, but emits Transfer-Encoding:
  chunked in place of Content-Length, since a stream's total length isn't known
  ahead of time. A bodyless status gets neither. `chunked?` (default true)
  false is for an HTTP/1.0 client, which has no chunked coding: then neither
  framing header is sent, and closing the connection ends the body (the
  caller must pass \"close\")."
  ([resp connection] (render-head resp connection true))
  ([resp connection chunked?]
   (let [{:keys [status headers]} resp
         status (or status 200)
         base   (if (or (bodyless-status? status) (not chunked?))
                  {"connection" connection}
                  {"transfer-encoding" "chunked" "connection" connection})
         hs     (merge (dissoc (user-headers headers) "content-length" "transfer-encoding") base)]
     (str (status-line status)
          (apply str (map (fn [[k v]] (str k ": " v "\r\n")) hs))
          "\r\n"))))

(defn render
  "Render `resp` (a map or bare string body) to an HTTP/1.1 response string.
  `connection` is the framework-controlled Connection header value (\"close\" |
  \"keep-alive\"); it always wins over a user header. `head?` (default false)
  renders the answer to a HEAD request: the same headers, Content-Length
  included, and no body. A HEAD handler that skips building the body can give
  the length itself: with an empty :body, its own Content-Length is kept. A
  bodyless status (see bodyless-status?) gets no body and no Content-Length."
  ([resp] (render resp "close"))
  ([resp connection] (render resp connection false))
  ([resp connection head?]
   (let [{:keys [status headers body]} (if (string? resp) {:status 200 :body resp} resp)
         status   (or status 200)
         body     (str body)
         no-body? (bodyless-status? status)
         user-hs  (user-headers headers)
         user-cl  (when (and head? (= "" body)) (get user-hs "content-length"))
         base     (cond
                    no-body? {"connection" connection}
                    user-cl  {"content-length" user-cl "connection" connection}
                    :else    {"content-length" (str (alength (.getBytes body "UTF-8"))) "connection" connection})
         hs       (merge (dissoc user-hs "content-length" "transfer-encoding") base)]
     (str (status-line status)
          (apply str (map (fn [[k v]] (str k ": " v "\r\n")) hs))
          "\r\n" (when-not (or head? no-body?) body)))))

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
  the UTF-8 bytes of `data` (coerced via str, same as render's body), CRLF.
  Returns nil for empty data — NOT a zero-length chunk. A zero-length chunk IS
  the wire's end-of-body terminator (see chunk-end); emitting one mid-stream
  would end the body early while the connection keeps writing after it,
  corrupting the framing for whatever comes next."
  [data]
  (let [body (.getBytes (str data) "UTF-8")
        n    (alength body)]
    (when (pos? n)
      (let [size (.getBytes (str (int->hex n) "\r\n") "UTF-8")
            crlf (.getBytes "\r\n" "UTF-8")
            out  (byte-array (+ (alength size) n (alength crlf)))]
        (dotimes [i (alength size)] (aset out i (aget size i)))
        (dotimes [i n] (aset out (+ (alength size) i) (aget body i)))
        (dotimes [i (alength crlf)] (aset out (+ (alength size) n i) (aget crlf i)))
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
