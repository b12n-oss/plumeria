(ns plumeria.gzip
  "gzip response compression as Ring middleware (F.14): wrap-gzip compresses a
  response when the client accepts gzip and the body is a compressible type,
  for every body kind but java.io.File, keeping each kind: a buffered body
  stays bytes, an InputStream or a seq becomes a compressing InputStream, and
  a :stream fn is wrapped so each write is compressed and flushed at once (SSE
  events aren't held back). A compressed response gets Content-Encoding: gzip,
  loses its Content-Length, has -gz added to its ETag and Vary:
  Accept-Encoding; a gzip client's If-None-Match / If-Match lose the -gz again
  before the handler sees them, so revalidation works.

  BREACH: a response that holds a secret and text the visitor controls must
  not be compressed. Answer false from :compress? for it, or don't wrap that
  route."
  (:require [clojure.string :as str]
            [plumeria.response :as response]))

;; ---- negotiation ----

(def ^:private q-value #"(?:0(?:\.[0-9]{0,3})?|1(?:\.0{0,3})?)")

(defn- coding-entry
  "One Accept-Encoding list entry as [coding q], coding lower-cased, q a double
  (1.0 when absent); nil for an empty entry or a malformed q."
  [^String entry]
  (let [[coding & params] (map str/trim (str/split entry #";"))
        coding (str/lower-case coding)]
    (when-not (str/blank? coding)
      (let [qp (some (fn [p] (let [[k v] (map str/trim (str/split p #"=" 2))]
                               (when (= "q" (str/lower-case k)) (or v ""))))
                     params)]
        (cond
          (nil? qp)                   [coding 1.0]
          (re-matches q-value qp)     [coding (Double/parseDouble qp)]
          :else                       nil)))))

(defn accepts-gzip?
  "Whether an Accept-Encoding header value accepts gzip (RFC 9110 §12.5.3).
  Codings compare case-insensitively as whole tokens and x-gzip counts as
  gzip. An explicit gzip entry decides alone (accepted when its q is above 0);
  without one, a * entry with q above 0 accepts. No header, an empty one or
  identity alone mean no; an entry with a malformed q is ignored."
  [header]
  (if (str/blank? header)
    false
    (let [entries  (keep coding-entry (str/split header #","))
          explicit (filter (fn [[c _]] (#{"gzip" "x-gzip"} c)) entries)
          star     (filter (fn [[c _]] (= "*" c)) entries)]
      (cond
        (seq explicit) (boolean (some (fn [[_ q]] (pos? q)) explicit))
        (seq star)     (boolean (some (fn [[_ q]] (pos? q)) star))
        :else          false))))

;; ---- entity tags ----

(defn gz-etag
  "An ETag value with -gz added inside its closing quote: \"abc\" -> \"abc-gz\",
  W/\"abc\" -> W/\"abc-gz\". A value that doesn't end in a quote, or already
  ends in -gz (plumeria.static tags its own gzip copies), is left as is."
  [^String etag]
  (if (and (> (count etag) 1) (str/ends-with? etag "\"") (not (str/ends-with? etag "-gz\"")))
    (str (subs etag 0 (dec (count etag))) "-gz\"")
    etag))

(defn strip-gz-etags
  "An If-None-Match / If-Match value with -gz removed from every entity-tag
  that ends with it inside its quotes (\"a-gz\" -> \"a\", W/\"a-gz\" -> W/\"a\"),
  so a handler compares the tags it issued. * and other tags are untouched,
  the list order is kept, and entries are rejoined with \", \". nil -> nil."
  [header]
  (when header
    (->> (str/split header #",")
         (map str/trim)
         (remove str/blank?)
         (map (fn [t] (if-let [[_ w body] (re-matches #"(W/)?\"(.*)-gz\"" t)]
                        (str w "\"" body "\"")
                        t)))
         (str/join ", "))))

;; ---- content types and Vary ----

(defn compressible?
  "The default :compressible? predicate on a Content-Type value: text/*,
  application/json, application/javascript, application/xml, any +json or
  +xml suffix, and image/svg+xml. Parameters are ignored; nil or blank is no."
  [content-type]
  (if (str/blank? content-type)
    false
    (let [t (str/lower-case (str/trim (first (str/split content-type #";"))))]
      (boolean
       (or (str/starts-with? t "text/")
           (#{"application/json" "application/javascript" "application/xml" "image/svg+xml"} t)
           (str/ends-with? t "+json")
           (str/ends-with? t "+xml"))))))

(defn- merge-vary
  "A Vary value (or nil) with Accept-Encoding added: no duplicate token
  (compared case-insensitively), and * left alone."
  [vary]
  (let [joined (if (sequential? vary) (str/join "," (map str vary)) (some-> vary str))
        tokens (when joined (map (fn [t] (str/lower-case (str/trim t))) (str/split joined #",")))]
    (cond
      (and (sequential? vary) (empty? vary)) ["Accept-Encoding"]
      (str/blank? joined)                    "Accept-Encoding"
      (some #{"*" "accept-encoding"} tokens) vary
      (sequential? vary)                     (conj (vec vary) "Accept-Encoding")
      :else                                  (str vary ", Accept-Encoding"))))

;; ---- response headers (Ring header names may be in any case) ----

(defn- hkey
  "The key in `headers` whose lower-cased name is `lc`, or nil."
  [headers lc]
  (some (fn [k] (when (= lc (str/lower-case (str k))) k)) (keys headers)))

(defn- hget
  "Header `lc`'s value as one string: a collection value (one line per element
  on the wire) is joined with \", \"; nil when absent."
  [headers lc]
  (when-let [k (hkey headers lc)]
    (let [v (get headers k)]
      (if (sequential? v) (str/join ", " (map str v)) (some-> v str)))))

(defn- hdissoc [headers lc] (if-let [k (hkey headers lc)] (dissoc headers k) headers))

(defn- hupdate
  "Set header `lc` to (f old-value), under its existing key, else under `canonical`."
  [headers lc canonical f]
  (let [k (or (hkey headers lc) canonical)]
    (assoc (or headers {}) k (f (get headers k)))))

;; ---- compressors ----

;; compressors created and not yet ended; each one holds a native zlib stream
(def ^:private live (atom 0))

(defn open-compressors
  "How many compressors this middleware has created and not yet ended. Each
  holds native zlib memory, so after every response settles this returns to
  what it was. A diagnostic, and what the tests check."
  []
  @live)

(def ^:private ^:const SLICE 65536)

(defn- end-compressor!
  "Close `gz` (ending its native stream) and count it ended. Never throws."
  [^java.util.zip.GZIPOutputStream gz]
  (try (.close gz) (catch Exception _ nil))
  (swap! live dec)
  nil)

(defn- gzip-bytes
  "`b` gzipped whole. The input goes to zlib in 64 KB slices, never as one
  write: a zlib call is C, which jolt's preemption can't interrupt, so one
  slice is the longest the carrier is held."
  ^bytes [^bytes b]
  (let [n  (alength b)
        bo (java.io.ByteArrayOutputStream. (int (max 64 (quot n 4))))
        gz (java.util.zip.GZIPOutputStream. bo)]
    (swap! live inc)
    (try
      (loop [off 0]
        (when (< off n)
          (.write gz b off (min SLICE (- n off)))
          (recur (+ off SLICE))))
      (.finish gz)
      (finally (end-compressor! gz)))
    (.toByteArray bo)))

;; ---- streamed bodies ----

;; a pull-style InputStream keeps `{k bytes, :pos n}` in an atom: `k` holds the
;; bytes handed out next and :pos how many of them are gone

(defn- pending?
  "Whether the bytes under `k` in `state` have any left to hand out."
  [state k]
  (let [{:keys [pos] :as m} @state
        ^bytes buf (get m k)]
    (boolean (and buf (< pos (alength buf))))))

(defn- copy-pending!
  "Copy up to `len` of the bytes left under `k` in `state` into `out` at
  `off`, advance :pos, and answer the count."
  [state k ^bytes out off len]
  (let [{:keys [pos] :as m} @state
        ^bytes buf (get m k)
        n (min len (- (alength buf) pos))]
    (System/arraycopy buf pos out off n)
    (swap! state assoc :pos (+ pos n))
    n))

(defn- read-one
  "One byte (0-255) through the bulk reader `rd`, or -1 at the end."
  [rd]
  (let [b (byte-array 1)]
    (if (= 1 (rd b 0 1)) (bit-and (aget b 0) 0xff) -1)))

(defn- puller
  "The bulk read fn `(rd out off len)` over `fill!`, which answers whether
  bytes are pending under `k` in `state`: 0 for a zero length, -1 at the end."
  [state k fill!]
  (fn [^bytes out off len]
    (cond
      (zero? len) 0
      (not (fill!)) -1
      :else (copy-pending! state k out off len))))

(defn- seq-stream
  "An InputStream over the elements of `xs` (response/data->bytes each), one
  element per read at most, so a reader pulling from it sees each element as
  soon as it is realised. Empty elements are skipped; close is a no-op."
  [xs]
  (let [state (atom {:xs (seq xs) :buf nil :pos 0})
        ;; answers true when bytes are pending, false at the end
        fill! (fn []
                (loop []
                  (cond
                    (pending? state :buf) true
                    (nil? (:xs @state)) false
                    :else (let [xs (:xs @state)
                                b  (response/data->bytes (first xs))]
                            (reset! state {:xs (next xs) :buf b :pos 0})
                            (recur)))))
        rd    (puller state :buf fill!)]
    (proxy [java.io.InputStream] []
      (read
        ([] (read-one rd))
        ([out] (rd out 0 (alength ^bytes out)))
        ([out off len] (rd out off len)))
      (close [] nil))))

(defn- open-compressor!
  "The state's compressor, creating it (over `bo`, sync-flushing) on first use."
  ^java.util.zip.GZIPOutputStream [state bo]
  (or (:gz @state)
      (let [g (java.util.zip.GZIPOutputStream. bo true)]
        (swap! live inc)
        (swap! state assoc :gz g)
        g)))

(defn- end-state-compressor!
  "End the state's compressor, if it still has one."
  [state]
  (when-let [gz (:gz @state)]
    (swap! state assoc :gz nil)
    (end-compressor! gz)))

(defn- hand-over!
  "Move what `bo` holds into the state as the pending bytes."
  [state ^java.io.ByteArrayOutputStream bo]
  (let [b (.toByteArray bo)]
    (.reset bo)
    (swap! state assoc :pending b :pos 0)))

(defn- compress-next!
  "Pull up to 64 KB from `src` through the compressor and leave what it
  produced pending. 0 ends the body too, as response/body-writer does: looping
  on it would spin the carrier forever."
  [state bo ^java.io.InputStream src ^bytes inbuf]
  (let [gz (open-compressor! state bo)
        n  (.read src inbuf 0 SLICE)]
    (if (pos? n)
      (do (.write gz inbuf 0 n) (.flush gz) (hand-over! state bo))
      (do (.finish gz) (hand-over! state bo) (end-state-compressor! state)
          (swap! state assoc :done true)))))

(defn- compressing-stream
  "An InputStream of `src` gzipped. Each pull reads up to 64 KB from `src`,
  writes it through a sync-flushing compressor and hands out what that
  produced, so nothing waits for the end of the source. The compressor is
  created on the first read and ended at the source's end or on close,
  whichever comes first; close also closes `src`."
  [^java.io.InputStream src]
  (let [bo      (java.io.ByteArrayOutputStream.)
        inbuf   (byte-array SLICE)
        ;; :gz nil before the first read; :done once the trailer is out
        state   (atom {:gz nil :done false :pending nil :pos 0})
        ;; answers true when compressed bytes are pending, false at the end
        fill!   (fn []
                  (loop []
                    (cond
                      (pending? state :pending) true
                      (:done @state) false
                      :else (do (compress-next! state bo src inbuf)
                                (recur)))))
        rd      (puller state :pending fill!)]
    (proxy [java.io.InputStream] []
      (read
        ([] (read-one rd))
        ([out] (rd out 0 (alength ^bytes out)))
        ([out off len] (rd out off len)))
      (available [] (let [{:keys [^bytes pending pos]} @state]
                      (if pending (- (alength pending) pos) 0)))
      (close [] (end-state-compressor! state) (.close src)))))

(defn- gzip-stream-fn
  "A :stream fn that runs `f` with a write! that compresses each write and
  passes the flushed bytes on to the real write! at once, then the trailer.
  The compressor is ended in a finally, so a throw from `f` (or from the real
  write!, a client that hung up) leaks nothing; the throw propagates."
  [f]
  (fn [write!]
    (let [bo (java.io.ByteArrayOutputStream.)
          gz (java.util.zip.GZIPOutputStream. bo true)
          emit! (fn [] (when (pos? (.size bo))
                         (let [b (.toByteArray bo)] (.reset bo) (write! b))))]
      (swap! live inc)
      (try
        (f (fn [data]
             (let [^bytes b (response/data->bytes data)]
               (when (pos? (alength b))
                 (.write gz b 0 (alength b))
                 (.flush gz)
                 (emit!)))))
        (.finish gz)
        (emit!)
        (finally (end-compressor! gz))))))

;; ---- the middleware ----

(defn- utf8-at-least?
  "Whether `s` encodes to at least `n` bytes of UTF-8, without encoding it.
  A Jolt String counts code points, each 1 to 4 bytes (a lone surrogate is
  3), so `n` chars or more always suffice and fewer than `n`/4 never do;
  only between the two are the chars counted, and only until `n` is reached."
  [^String s n]
  (let [len (.length s)]
    (cond
      (>= len n) true
      (< (* 4 len) n) false
      :else (loop [i 0 total 0]
              (cond
                (>= total n) true
                (= i len) false
                :else (let [c (int (.charAt s i))]
                        (recur (inc i) (+ total (cond (< c 0x80) 1
                                                      (< c 0x800) 2
                                                      (< c 0x10000) 3
                                                      :else 4)))))))))

(defn- compressor-for
  "A fn that turns `resp` into its compressed form (body or :stream replaced),
  or nil when the body isn't one this middleware handles."
  [resp min-size]
  (let [body (:body resp)]
    (cond
      (:stream resp)
      (fn [] (update resp :stream gzip-stream-fn))
      (instance? java.io.InputStream body)
      (fn [] (assoc resp :body (compressing-stream body)))
      (sequential? body)
      (fn [] (assoc resp :body (compressing-stream (seq-stream body))))
      ;; a String is encoded only when it is compressed: the decline path
      ;; (a client without gzip) needs its size and nothing else
      (string? body)
      (when (utf8-at-least? body min-size)
        (fn [] (assoc resp :body (gzip-bytes (.getBytes ^String body "UTF-8")))))
      (bytes? body)
      (when (>= (alength ^bytes body) min-size)
        (fn [] (assoc resp :body (gzip-bytes body))))
      :else nil)))

(defn- bodyless-or-partial? [status]
  (or (<= 100 status 199) (= 204 status) (= 206 status) (= 304 status)))

(defn- strip-request-etags [req]
  (reduce (fn [req h] (if (get-in req [:headers h]) (update-in req [:headers h] strip-gz-etags) req))
          req ["if-none-match" "if-match"]))

(defn- with-vary [resp] (update resp :headers hupdate "vary" "Vary" merge-vary))

(defn- with-gz-etag [resp]
  (if (hkey (:headers resp) "etag")
    (update resp :headers hupdate "etag" "ETag"
            (fn [v] (if (sequential? v) (mapv (fn [x] (gz-etag (str x))) v) (gz-etag (str v)))))
    resp))

(defn- revalidated-304
  "A 304 for a compressed copy gets the -gz ETag and Vary a compressed 200
  would have carried; any other 304 passes."
  [resp accepted? revalidated-gz? encoded? no-xform?]
  (if (and accepted? revalidated-gz? (not encoded?) (not no-xform?))
    (-> resp with-gz-etag with-vary)
    resp))

(defn- compress-or-vary
  "Compress `resp` when its body is one this middleware handles (`compress`
  is its compressor fn, or nil) and the client accepts gzip; else only add Vary."
  [resp compress accepted?]
  (cond
    (nil? compress) resp
    accepted?       (-> (compress)
                        (update :headers hdissoc "content-length")
                        (update :headers hupdate "content-encoding" "Content-Encoding" (constantly "gzip"))
                        with-gz-etag
                        with-vary)
    :else           (with-vary resp)))

(defn- gzip-response
  "`revalidated-gz?` is whether the 304 the handler may answer is for a
  compressed copy: the client sent no If-None-Match, or one with a -gz tag."
  [req resp accepted? revalidated-gz? {:keys [min-size compressible? compress?]}]
  (let [hs        (:headers resp)
        status    (or (:status resp) 200)
        encoded?  (some? (hkey hs "content-encoding"))
        no-xform? (str/includes? (str/lower-case (str (hget hs "cache-control"))) "no-transform")]
    (cond
      (not (compress? req resp)) resp
      (= 304 status) (revalidated-304 resp accepted? revalidated-gz? encoded? no-xform?)
      (or (bodyless-or-partial? status) encoded? no-xform?
          (not (compressible? (hget hs "content-type"))))
      resp
      :else (compress-or-vary resp (compressor-for resp min-size) accepted?))))

(defn wrap-gzip
  "Ring middleware: gzip the response when the client accepts it. Options:
  :min-size (default 1024): a String or byte[] body shorter than this many
    bytes goes out as is (a stream is always compressed);
  :compressible? (default compressible?): a fn of the Content-Type value;
  :compress? (default always): (fn [request response] bool), false leaves
    the response untouched; the BREACH opt-out.
  A response is compressed only when its status isn't 1xx, 204, 206 or 304,
  it has no Content-Encoding, Cache-Control doesn't say no-transform, and the
  type is compressible. Any response that could be compressed gets Vary:
  Accept-Encoding. A 304 for a gzip client gets the -gz ETag a compressed 200
  would have carried."
  ([handler] (wrap-gzip handler {}))
  ([handler opts]
   (let [opts (merge {:min-size 1024 :compressible? compressible? :compress? (constantly true)} opts)]
     (letfn [(prepare [req]
               (let [accepted? (accepts-gzip? (get-in req [:headers "accept-encoding"]))
                     inm       (get-in req [:headers "if-none-match"])
                     ;; a 304 answering plain tags revalidates an uncompressed copy:
                     ;; it keeps its ETag, so the cache's validator still matches
                     gz-copy?  (or (nil? inm)
                                   (boolean (some (fn [t] (re-matches #"(W/)?\".*-gz\"" (str/trim t)))
                                                  (str/split inm #","))))]
                 [(if accepted? (strip-request-etags req) req)
                  (fn [resp] (if (map? resp) (gzip-response req resp accepted? gz-copy? opts) resp))]))]
       ;; both Ring arities (F.13b)
       (fn
         ([req] (let [[req' post] (prepare req)] (post (handler req'))))
         ([req respond raise]
          (let [[req' post] (prepare req)]
            (handler req'
                     (fn [resp] (response/respond-with #(post resp) respond raise))
                     raise))))))))
