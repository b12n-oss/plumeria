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
  (:require [clojure.string :as str]))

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

(defn- gz-etag
  "An ETag value with -gz added inside its closing quote: \"abc\" -> \"abc-gz\",
  W/\"abc\" -> W/\"abc-gz\". A value that doesn't end in a quote is left as is."
  [^String etag]
  (if (and (> (count etag) 1) (str/ends-with? etag "\""))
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
  (let [tokens (when vary (map (fn [t] (str/lower-case (str/trim t))) (str/split vary #",")))]
    (cond
      (str/blank? vary)                     "Accept-Encoding"
      (some #{"*" "accept-encoding"} tokens) vary
      :else                                 (str vary ", Accept-Encoding"))))
