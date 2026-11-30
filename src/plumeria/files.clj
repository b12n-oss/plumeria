(ns plumeria.files
  "Conditional requests and byte ranges for file responses (F.15): HTTP dates
  (RFC 9110 5.6.7), file ETags, Range parsing (RFC 9110 14), and `conditional`,
  which turns a 200 for a whole representation into a 304, 206 or 416 as the
  request asks. All of it is pure except wrap-file-conditions, which stats the
  File a handler returns. plumeria.static builds on the same `conditional`."
  (:require [clojure.string :as str]
            [plumeria.response :as response]))

;; ---- HTTP dates -------------------------------------------------------------
;; Civil-date arithmetic (days since 1970-01-01 <-> year/month/day, after
;; Howard Hinnant's algorithms), so no java.util date or Locale is needed.

(def ^:private day-names ["Sun" "Mon" "Tue" "Wed" "Thu" "Fri" "Sat"])
(def ^:private long-day-names ["Sunday" "Monday" "Tuesday" "Wednesday" "Thursday" "Friday" "Saturday"])
(def ^:private month-names ["Jan" "Feb" "Mar" "Apr" "May" "Jun" "Jul" "Aug" "Sep" "Oct" "Nov" "Dec"])
(def ^:private month-index (zipmap month-names (range 1 13)))

(defn- civil-from-days
  "[year month day] for `z` days since 1970-01-01."
  [z]
  (let [z   (+ z 719468)
        era (quot (if (>= z 0) z (- z 146096)) 146097)
        doe (- z (* era 146097))
        yoe (quot (- doe (quot doe 1460) (- (quot doe 36524)) (quot doe 146096)) 365)
        doy (- doe (- (+ (* 365 yoe) (quot yoe 4)) (quot yoe 100)))
        mp  (quot (+ (* 5 doy) 2) 153)
        d   (inc (- doy (quot (+ (* 153 mp) 2) 5)))
        m   (if (< mp 10) (+ mp 3) (- mp 9))]
    [(+ yoe (* era 400) (if (<= m 2) 1 0)) m d]))

(defn- days-from-civil
  "Days since 1970-01-01 for year `y`, month `m` (1-12), day `d`."
  [y m d]
  (let [y   (if (<= m 2) (dec y) y)
        era (quot (if (>= y 0) y (- y 399)) 400)
        yoe (- y (* era 400))
        doy (+ (quot (+ (* 153 (if (> m 2) (- m 3) (+ m 9))) 2) 5) (dec d))
        doe (+ (* yoe 365) (quot yoe 4) (- (quot yoe 100)) doy)]
    (+ (* era 146097) doe -719468)))

(defn- leap? [y] (and (zero? (mod y 4)) (or (pos? (mod y 100)) (zero? (mod y 400)))))
(defn- days-in-month [y m]
  (case (int m) 2 (if (leap? y) 29 28) (4 6 9 11) 30 31))

(defn- pad2 [n] (if (< n 10) (str "0" n) (str n)))

(defn http-date
  "Epoch milliseconds `ms` as an IMF-fixdate (\"Sun, 06 Nov 1994 08:49:37 GMT\");
  the milliseconds are dropped."
  [ms]
  (let [secs (Math/floorDiv (long ms) 1000)
        days (Math/floorDiv secs 86400)
        sod  (Math/floorMod secs 86400)
        [y m d] (civil-from-days days)]
    (str (day-names (int (Math/floorMod (+ days 4) 7))) ", " (pad2 d) " " (month-names (dec m)) " "
         y " " (pad2 (quot sod 3600)) ":" (pad2 (quot (mod sod 3600) 60)) ":" (pad2 (mod sod 60)) " GMT")))

(def ^:private imf-re
  #"^(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun), (\d{2}) (Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) (\d{4}) (\d{2}):(\d{2}):(\d{2}) GMT$")
(def ^:private rfc850-re
  #"^(?:Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday), (\d{2})-(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)-(\d{2}) (\d{2}):(\d{2}):(\d{2}) GMT$")
(def ^:private asctime-re
  #"^(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun) (Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) ( \d|\d{2}) (\d{2}):(\d{2}):(\d{2}) (\d{4})$")

(defn- current-year [] (first (civil-from-days (Math/floorDiv (System/currentTimeMillis) 86400000))))

(defn- two-digit-year
  "RFC 9110 5.6.7: a two-digit year more than 50 years in the future is the
  most recent past year with the same last two digits."
  [yy]
  (let [now (current-year)
        y   (+ (- now (mod now 100)) yy)]
    (if (> y (+ now 50)) (- y 100) y)))

(defn- date-ms [y m d hh mi ss]
  (when (and (<= 1 m 12) (<= 1 d (days-in-month y m)) (< hh 24) (< mi 60) (<= ss 60))
    (* 1000 (+ (* 86400 (days-from-civil y m d)) (* 3600 hh) (* 60 mi) (min ss 59)))))

(defn parse-http-date
  "Epoch milliseconds for an HTTP date in any of RFC 9110's three forms
  (IMF-fixdate, RFC 850, asctime), or nil for anything else."
  [s]
  (when (string? s)
    (let [n #(parse-long (str/trim %))]
      (if-let [[_ d mo y hh mi ss] (re-matches imf-re s)]
        (date-ms (n y) (month-index mo) (n d) (n hh) (n mi) (n ss))
        (if-let [[_ d mo yy hh mi ss] (re-matches rfc850-re s)]
          (date-ms (two-digit-year (n yy)) (month-index mo) (n d) (n hh) (n mi) (n ss))
          (when-let [[_ mo d hh mi ss y] (re-matches asctime-re s)]
            (date-ms (n y) (month-index mo) (n d) (n hh) (n mi) (n ss))))))))

;; ---- entity tags -------------------------------------------------------------

(defn file-etag
  "A strong ETag for a file of `size` bytes last modified at `mtime` (epoch
  ms): \"<size hex>-<mtime hex>\", as nginx builds one."
  [size mtime]
  (str "\"" (Long/toHexString (long size)) "-" (Long/toHexString (long mtime)) "\""))

(defn- opaque [^String tag] (if (str/starts-with? tag "W/") (subs tag 2) tag))

(defn none-match?
  "Whether an If-None-Match `header` matches `etag` by weak comparison: `*`, or
  any listed entity tag equal to it once W/ is set aside on both."
  [header etag]
  (cond
    (str/blank? header) false
    (= "*" (str/trim header)) true
    :else (let [want (opaque etag)]
            (boolean (some #(= want (opaque %)) (re-seq #"(?:W/)?\"[^\"]*\"" header))))))

(defn strong-match?
  "Strong comparison: neither tag weak, and equal."
  [tag etag]
  (boolean (and tag etag (not (str/starts-with? tag "W/")) (not (str/starts-with? etag "W/"))
                (= (str/trim tag) etag))))

;; ---- Range -------------------------------------------------------------------

(defn- range-spec
  "The \"a-b\" part of a single-range `bytes=` header, or nil for anything
  else (not a string, another unit, several ranges)."
  [header]
  (when (string? header)
    (let [[_ spec] (re-matches #"(?i)^\s*bytes\s*=\s*(.*?)\s*$" header)]
      (when (and spec (not (str/includes? spec ",")))
        spec))))

(defn- range-bounds
  "[a b] from \"a-b\" (each a long or nil), or nil when malformed."
  [spec]
  (when-let [[_ a b] (re-matches #"^(\d*)\s*-\s*(\d*)$" spec)]
    [(when (seq a) (parse-long a)) (when (seq b) (parse-long b))]))

(defn- clamp-range [a b size]
  (cond
    (and (nil? a) (nil? b)) nil
    (nil? a) (if (or (zero? b) (zero? size)) :unsatisfiable [(max 0 (- size b)) (dec size)])
    (>= a size) :unsatisfiable
    (nil? b) [a (dec size)]
    (< b a) nil
    :else [a (min b (dec size))]))

(defn parse-range
  "A Range `header` against a representation of `size` bytes: [start end]
  (inclusive) for one satisfiable byte range, :unsatisfiable (416), or nil to
  ignore the header (absent, another unit, malformed, or more than one range,
  which RFC 9110 lets a server answer with the whole representation)."
  [header size]
  (when-let [[a b] (some-> header range-spec range-bounds)]
    (clamp-range a b size)))

;; ---- conditional responses ---------------------------------------------------

(defn- hkey
  "The key in `headers` whose name is `lc` ignoring case, or nil."
  [headers lc]
  (some (fn [k] (when (= lc (str/lower-case (name k))) k)) (keys headers)))

(defn- hget [headers lc] (when-let [k (hkey headers lc)] (get headers k)))

(defn- hset
  "`headers` with any header named `lc` (ignoring case) replaced by `canonical` `v`."
  [headers lc canonical v]
  (assoc (if-let [k (hkey headers lc)] (dissoc headers k) headers) canonical v))

;; what a 304 keeps of the 200 it stands for (RFC 9110 15.4.5)
(def ^:private kept-by-304 #{"etag" "last-modified" "cache-control" "vary" "expires" "content-location"})

(defn- if-range-holds?
  "Whether an If-Range value lets a Range apply: an entity tag must match
  strongly, a date must equal the Last-Modified value exactly. Absent: yes."
  [if-range etag last-modified]
  (cond
    (nil? if-range) true
    (let [t (str/trim if-range)] (or (str/starts-with? t "\"") (str/starts-with? t "W/")))
    (strong-match? if-range etag)
    :else (let [a (parse-http-date (str/trim if-range)) b (parse-http-date last-modified)]
            (boolean (and a b (= a b))))))

(defn- not-modified?
  "Whether the request's If-None-Match (weak comparison), or without one its
  If-Modified-Since, says the client's copy is current."
  [rh etag mtime]
  (let [inm (get rh "if-none-match")]
    (if (some? inm)
      (none-match? inm etag)
      (when-let [ims (parse-http-date (get rh "if-modified-since"))]
        (<= (quot mtime 1000) (quot ims 1000))))))

(defn- range-response
  "`resp` as a 206 or 416 for a satisfiable or unsatisfiable `r` (from
  parse-range), else as it was."
  [resp hs r size slice]
  (cond
    (nil? r) resp
    (= :unsatisfiable r)
    (assoc resp :status 416 :body nil
           :headers (hset hs "content-range" "Content-Range" (str "bytes */" size)))
    :else
    (let [[start end] r]
      (assoc resp :status 206 :body (slice start (inc (- end start)))
             :headers (hset hs "content-range" "Content-Range"
                            (str "bytes " start "-" end "/" size))))))

(defn conditional
  "Answer request `req` from `resp`, a 200 whose body is the whole
  representation, as its conditional and Range headers ask. `meta`:
  :size (bytes), :mtime (epoch ms), :etag and :last-modified (the header values
  to send and compare), :slice (fn [start length] -> a body for those bytes).

  For GET and HEAD with status 200 (or none): sets ETag, Last-Modified and
  Accept-Ranges: bytes (replacing any of the same name), then answers 304 when
  If-None-Match matches (weakly), or, without If-None-Match, when the file is
  no newer than If-Modified-Since. A GET with one satisfiable byte range (and
  an If-Range that holds) gets 206 with Content-Range and (slice start length);
  an unsatisfiable one 416 with Content-Range: bytes */size. Anything else,
  including another method or status, is `resp` as it was (with the
  validators, for GET/HEAD 200)."
  [req resp {:keys [size mtime etag last-modified slice]}]
  (let [method (:request-method req)]
    (if-not (and (#{:get :head} method) (= 200 (or (:status resp) 200)))
      resp
      (let [hs   (-> (or (:headers resp) {})
                     (hset "etag" "ETag" etag)
                     (hset "last-modified" "Last-Modified" last-modified)
                     (hset "accept-ranges" "Accept-Ranges" "bytes"))
            resp (assoc resp :headers hs)
            rh   (or (:headers req) {})]
        (cond
          (not-modified? rh etag mtime)
          {:status 304
           :headers (into {} (filter (fn [[k _]] (kept-by-304 (str/lower-case (name k)))) hs))
           :body nil}

          (or (not= :get method)
              (not (if-range-holds? (get rh "if-range") etag last-modified)))
          resp

          :else
          (range-response resp hs (parse-range (get rh "range") size) size slice))))))

(defn wrap-file-conditions
  "Ring middleware: a GET or HEAD answered 200 with a java.io.File body gets
  ETag, Last-Modified and Accept-Ranges, and 304, 206 or 416 as the request's
  conditional and Range headers ask (see conditional). A handler's own ETag or
  Last-Modified is kept and compared. The File is the whole representation; a
  response/file-range body (a slice the handler chose) passes through as is."
  [handler]
  (letfn [(post [req resp]
    (let [body (when (map? resp) (:body resp))]
      ;; a File that isn't there is left for core's 500: a size and mtime of
      ;; 0 would otherwise answer 304 or 416 and hide the handler's mistake
      (if (and (instance? java.io.File body)
               (.isFile ^java.io.File body)
               (#{:get :head} (:request-method req))
               (= 200 (or (:status resp) 200)))
        (let [^java.io.File f body
              size  (.length f)
              mtime (.lastModified f)
              hs    (or (:headers resp) {})]
          (conditional req resp {:size size :mtime mtime
                                 :etag (or (hget hs "etag") (file-etag size mtime))
                                 :last-modified (or (hget hs "last-modified") (http-date mtime))
                                 :slice #(response/file-range f %1 %2)}))
        resp)))]
    ;; both Ring arities (F.13b)
    (fn ([req] (post req (handler req)))
        ([req respond raise]
         (handler req
                  (fn [resp] (response/respond-with #(post req resp) respond raise))
                  raise)))))
