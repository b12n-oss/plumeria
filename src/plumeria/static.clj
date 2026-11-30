(ns plumeria.static
  "Serve a directory (F.15): wrap-static resolves a request path safely under a
  root, answers files with a content type, validators, 304/206/416 (through
  plumeria.files/conditional), index files and an optional SPA fallback, and
  keeps small files in memory with a gzipped copy of text. Anything it doesn't
  serve (another method, a path outside the mount, an unsafe path, a missing
  file) goes to the wrapped handler, so a traversal attempt looks exactly like
  a miss."
  (:require [clojure.string :as str]
            [jolt.fibers :as fib]
            [plumeria.conn :as conn]
            [plumeria.files :as files]
            [plumeria.gzip :as gzip]
            [plumeria.response :as response]))

;; Adapted from jolt-lang/ring-chez-adapter (EPL-2.0),
;; ring_chez/middleware/static.clj: the mime table, the dotfile rule and the
;; real-path containment check. Changes: each segment is decoded on its own and
;; a malformed escape, an encoded / or \, or an empty segment is refused rather
;; than passed through; containment compares Paths, not string prefixes.

(def default-mime-types
  "Extension (lower case) -> Content-Type. Unknown extensions are
  application/octet-stream, as RFC 9110 says to send when you don't know."
  {"html" "text/html; charset=utf-8"   "htm"  "text/html; charset=utf-8"
   "css"  "text/css; charset=utf-8"    "js"   "text/javascript; charset=utf-8"
   "mjs"  "text/javascript; charset=utf-8" "json" "application/json"
   "map"  "application/json"           "txt"  "text/plain; charset=utf-8"
   "xml"  "application/xml"            "svg"  "image/svg+xml"
   "png"  "image/png"                  "jpg"  "image/jpeg"
   "jpeg" "image/jpeg"                 "gif"  "image/gif"
   "webp" "image/webp"                 "avif" "image/avif"
   "ico"  "image/x-icon"               "pdf"  "application/pdf"
   "woff" "font/woff"                  "woff2" "font/woff2"
   "ttf"  "font/ttf"                   "otf"  "font/otf"
   "wasm" "application/wasm"           "csv"  "text/csv; charset=utf-8"
   "md"   "text/markdown; charset=utf-8"
   "mp4"  "video/mp4"                  "webm" "video/webm"
   "mov"  "video/quicktime"            "mp3"  "audio/mpeg"
   "ogg"  "audio/ogg"                  "wav"  "audio/wav"
   "m4a"  "audio/mp4"                  "zip"  "application/zip"
   "gz"   "application/gzip"           "webmanifest" "application/manifest+json"})

(defn- extension [^String name]
  (when-let [i (str/last-index-of name ".")]
    (str/lower-case (subs name (inc i)))))

(defn content-type
  "The Content-Type for `file-name` by its extension in `mime-types`."
  [file-name mime-types]
  (get mime-types (extension file-name) "application/octet-stream"))

;; ---- request paths ---------------------------------------------------------

(defn- hex-digit [c] (Character/digit (char c) 16))

(defn- escape-byte
  "The byte of the %XX escape at index i of s (length n), or nil when it is
  truncated or not hex."
  [^String s i n]
  (when (< (+ i 2) n)
    (let [hi (hex-digit (.charAt s (inc i)))
          lo (hex-digit (.charAt s (+ i 2)))]
      (when (and (>= hi 0) (>= lo 0))
        (int (+ (* 16 hi) lo))))))

(defn- decode-step!
  "Write the byte(s) of the character or %XX escape at index i of s (length n)
  to `out` and answer the next index, or nil for a malformed escape."
  [^java.io.ByteArrayOutputStream out ^String s i n]
  (let [c (.charAt s i)]
    (if (= \% c)
      (when-let [b (escape-byte s i n)]
        (.write out ^int b)
        (+ i 3))
      (let [bs (.getBytes (str c) "UTF-8")]
        (.write out bs 0 (alength bs))
        (inc i)))))

(defn- decode-segment
  "Percent-decode one path segment as UTF-8, or nil for a malformed escape."
  [^String s]
  (if-not (str/includes? s "%")
    s
    (let [out (java.io.ByteArrayOutputStream.)
          n   (count s)]
      (loop [i 0]
        (if (>= i n)
          (String. (.toByteArray out) "UTF-8")
          (when-let [next-i (decode-step! out s i n)]
            (recur next-i)))))))

(defn- unsafe-segment? [^String seg first?]
  (or (= "" seg) (= "." seg) (= ".." seg)
      (str/includes? seg "/") (str/includes? seg "\\") (str/includes? seg "\u0000")
      ;; .env, .git/config: mounting a project directory must not serve them;
      ;; /.well-known/ (ACME, security.txt) stays reachable
      (and (str/starts-with? seg ".") (not (and first? (= ".well-known" seg))))))

(defn- under-prefix
  "`uri` with the mount `prefix` cut off (\"\" for the mount's root without its
  slash), or nil when it isn't under the prefix."
  [^String uri prefix]
  (cond
    (str/blank? prefix) uri
    (= uri prefix) ""
    (str/starts-with? uri (str prefix "/")) (subs uri (count prefix))
    :else nil))

(defn- safe-segments
  "`parts` percent-decoded, or nil when any is malformed or unsafe."
  [parts]
  (let [decoded (mapv decode-segment parts)]
    (when-not (or (some nil? decoded)
                  (some true? (map-indexed (fn [i s] (unsafe-segment? s (zero? i))) decoded)))
      decoded)))

(defn request-segments
  "The request path `uri` (no query) under the mount `prefix` (nil mounts at
  /): nil when it isn't under the prefix, :unsafe when it must not be resolved,
  else {:segments [decoded ...] :dir? bool}, :dir? true when the path ends in
  a slash. \"/assets\" with prefix \"/assets\" is the mount's root without its
  slash ({:segments [] :dir? false})."
  [^String uri prefix]
  (when-let [raw (under-prefix uri prefix)]
    (let [dir?  (or (str/ends-with? raw "/") (and (str/blank? prefix) (= "" raw)))
          inner (-> raw (str/replace #"^/" "") (str/replace #"/$" ""))
          parts (if (= "" inner) [] (str/split inner #"/" -1))]
      (if-let [decoded (when-not (some #(= "" %) parts) (safe-segments parts))]
        {:segments decoded :dir? dir?}
        :unsafe))))

(def ^:private no-link-opts (into-array java.nio.file.LinkOption []))

(defn resolve-file
  "The java.io.File that `segments` name under `root-real` (the root's
  toRealPath), when it is a regular file or a directory whose real path lies
  under the root (compared as Paths, so /srv/site2 is not under /srv/site), or
  nil. Without :allow-symlinks? any symlink on the way is refused, even one
  pointing inside the root; with it, only links that stay inside are followed."
  [^java.nio.file.Path root-real segments {:keys [allow-symlinks?]}]
  (try
    (let [steps (reductions (fn [^java.nio.file.Path p ^String seg] (.resolve p seg)) root-real segments)
          ^java.nio.file.Path cand (last steps)]
      (when (and (or allow-symlinks?
                     (not-any? #(java.nio.file.Files/isSymbolicLink %) (rest steps)))
                 (java.nio.file.Files/exists cand no-link-opts))
        (let [real (.toRealPath cand no-link-opts)]
          (when (and (.startsWith real root-real)
                     (or (java.nio.file.Files/isRegularFile real no-link-opts)
                         (java.nio.file.Files/isDirectory real no-link-opts)))
            (.toFile real)))))
    (catch Exception _ nil)))

;; ---- wrap-static -----------------------------------------------------------

(def ^:private default-opts
  {:prefix nil :index-files ["index.html"] :allow-symlinks? false
   :cache-control nil :spa-fallback nil :mime-types {}
   :cache? true :cache nil :stat-window-ms 1000
   :max-cache-file-bytes 1048576 :max-cache-bytes 67108864 :max-cache-entries 4096
   :gzip? true :gzip-min-size 1024})

(defn- root-real-of
  "The real Path of the mount root, or throw: a missing root is a startup
  mistake, not a run of 404s."
  [root]
  (let [^java.io.File f (if (instance? java.io.File root) root (java.io.File. (str root)))]
    (when-not (.isDirectory f)
      (throw (IllegalArgumentException. (str "wrap-static: root is not a directory: " f))))
    (.toRealPath (.toPath f) no-link-opts)))

(defn- cache-control-for [cc rel]
  (cond (string? cc) cc
        (ifn? cc)    (cc rel)
        :else        nil))

(defn- file-response
  "A 200 for `f` with its content type and `cc` (a Cache-Control value or nil),
  made conditional (304/206/416) for `req`."
  [req ^java.io.File f cc opts]
  (let [size  (.length f)
        mtime (.lastModified f)
        hs    (cond-> {"Content-Type" (content-type (.getName f) (:mime-types opts))}
                cc (assoc "Cache-Control" cc))]
    (files/conditional req {:status 200 :headers hs :body f}
                       {:size size :mtime mtime
                        :etag (files/file-etag size mtime)
                        :last-modified (files/http-date mtime)
                        :slice #(response/file-range f %1 %2)})))

(defn- index-hit
  "The first of `index-files` that exists as a regular file in the directory
  named by `segments`: {:file g :rel \"a/b/index.html\"}, or nil."
  [root-real segments opts]
  (some (fn [ix]
          (let [ss (conj segments ix)
                ^java.io.File g (resolve-file root-real ss opts)]
            (when (and g (.isFile g)) {:file g :rel (str/join "/" ss)})))
        (:index-files opts)))

(defn- locate-in
  "locate for a safe path: `f` is what its `segments` resolve to (or nil)."
  [req root-real opts {:keys [segments dir?]} ^java.io.File f]
  (cond
    (nil? f) nil
    (.isDirectory f)
    (if dir?
      (index-hit root-real segments opts)
      {:redirect (str (:uri req) "/" (when-let [q (:query-string req)] (str "?" q)))})
    dir? nil
    :else {:file f :rel (str/join "/" segments)}))

(defn- locate
  "What a request names under the mount: nil (not ours: hand it on),
  {:redirect location} for a directory asked for without its slash, or
  {:file f :rel \"a/b.css\"}."
  [req root-real opts]
  (when (#{:get :head} (:request-method req))
    (let [r (request-segments (:uri req) (:prefix opts))]
      (when (map? r)
        (locate-in req root-real opts r (resolve-file root-real (:segments r) opts))))))

(defn- spa-request?
  "A navigation the SPA fallback answers: GET or HEAD, Accept includes
  text/html, and the path's last segment has no dot (so /app.js stays 404)."
  [req]
  (and (#{:get :head} (:request-method req))
       (str/includes? (str/lower-case (str (get-in req [:headers "accept"]))) "text/html")
       (not (str/includes? (or (last (str/split (:uri req) #"/")) "") "."))))

;; ---- the in-memory cache -----------------------------------------------------
;; Adapted from jolt-lang/ring-chez-adapter (EPL-2.0),
;; ring_chez/middleware/static.clj (new-cache, build-entry, evict-to-fit,
;; store!, current?, lookup). Changes: the clock is conn/now-ms (monotonic,
;; invariant 3); a file is read on the server's disk pool; a read that fails or
;; comes up short is a miss and stores nothing.
;;
;; Keyed by the request path under the mount, so a hit inside the stat window
;; makes no filesystem call at all. Eviction is oldest-stored first, so a hit
;; is a read of the atom and never a write.

(defn new-cache
  "A cache wrap-static mounts can share (:cache); each mount makes its own by
  default."
  []
  (atom {:entries {} :bytes 0}))

(defn cache-stats
  "{:entries n :bytes n}: how many paths `cache` holds, and the bytes of file
  content (gzip copies not counted) it keeps in memory."
  [cache]
  (let [c @cache] {:entries (count (:entries c)) :bytes (:bytes c)}))

(defn- read-file-bytes
  "All `size` bytes of `f`, or nil when it holds fewer (it changed under us)."
  ^bytes [^java.io.File f size]
  (let [buf (byte-array size)]
    (with-open [in (java.io.FileInputStream. f)]
      (loop [off 0]
        (if (>= off size)
          buf
          (let [n (.read in buf off (- size off))]
            (when (pos? n) (recur (+ off n)))))))))

(defn- on-pool
  "(f) on the disk pool when there is one (a fiber there, the caller parked on
  a promise), else on the calling fiber. A throw answers nil."
  [pool f]
  (if pool
    (let [p (promise)]
      (try (fib/spawn (fn [] (deliver p (try (f) (catch Exception _ nil)))) {:pool pool})
           (catch Exception _ (deliver p nil)))
      @p)
    (try (f) (catch Exception _ nil))))

(defn- entry-bytes ^long [e] (if-let [^bytes b (:bytes e)] (alength b) 0))

(defn- build-entry
  "A cache entry for `f`, its bytes read when it is small enough; nil when
  that read fails."
  [^java.io.File f rel now pool {:keys [mime-types max-cache-file-bytes]}]
  (let [size  (.length f)
        mtime (.lastModified f)
        small? (<= size max-cache-file-bytes)
        bytes (when small? (on-pool pool #(read-file-bytes f size)))]
    (when (or (not small?) bytes)
      {:file f :rel rel :size size :mtime mtime
       :etag (files/file-etag size mtime) :last-modified (files/http-date mtime)
       :content-type (content-type (.getName f) mime-types)
       :bytes bytes :gzip (atom nil) :checked-at now :stored-at now})))

(defn- without [c key]
  (if-let [old (get-in c [:entries key])]
    (-> c (update :entries dissoc key) (update :bytes - (entry-bytes old)))
    c))

(defn- evict-to-fit
  "Drop oldest-stored entries until `incoming` bytes and one more entry fit."
  [c incoming {:keys [max-cache-bytes max-cache-entries]}]
  (loop [c c]
    (if (and (<= (+ (:bytes c) incoming) max-cache-bytes)
             (< (count (:entries c)) max-cache-entries))
      c
      (if-let [[k _] (first (sort-by (comp :stored-at val) (:entries c)))]
        (recur (without c k))
        c))))

(defn- store! [cache key e opts]
  (when (<= (entry-bytes e) (:max-cache-bytes opts))
    (swap! cache (fn [c] (let [c (evict-to-fit (without c key) (entry-bytes e) opts)]
                           (-> c (assoc-in [:entries key] e) (update :bytes + (entry-bytes e)))))))
  e)

(defn- current?
  "The file behind entry `e` is still the one it was built from: one stat."
  [e]
  (let [^java.io.File f (:file e)]
    (and (= (:mtime e) (.lastModified f)) (= (:size e) (.length f)))))

(defn- cached-locate
  "locate through `cache`: {:entry e}, {:redirect location}, or nil (a miss:
  misses are never cached, so a file that appears later is served)."
  [cache key req root-real opts]
  (let [now (conn/now-ms)
        e   (get-in @cache [:entries key])]
    (cond
      (and e (< (- now (:checked-at e)) (:stat-window-ms opts))) {:entry e}
      (and e (current? e))
      (do (swap! cache (fn [c] (if (get-in c [:entries key]) (assoc-in c [:entries key :checked-at] now) c)))
          {:entry (assoc e :checked-at now)})
      :else
      (let [hit (locate req root-real opts)]
        (cond
          (:file hit)
          (if-let [e (build-entry (:file hit) (:rel hit) now (:plumeria/file-pool req) opts)]
            {:entry (store! cache key e opts)}
            (do (swap! cache without key) nil))
          :else (do (swap! cache without key) hit))))))

(defn- gzip-copy
  "Entry `e`'s bytes gzipped, built once and kept in the entry. The stream is
  closed on every path (an unclosed jolt GZIPOutputStream keeps native memory)."
  ^bytes [e pool]
  (or @(:gzip e)
      (when-let [b (on-pool pool
                            #(let [out (java.io.ByteArrayOutputStream.)
                                   gz  (java.util.zip.GZIPOutputStream. out)]
                               (try (.write gz ^bytes (:bytes e) 0 (alength ^bytes (:bytes e)))
                                    (finally (.close gz)))
                               (.toByteArray out)))]
        (reset! (:gzip e) b)
        b)))

(defn- byte-slice [^bytes b] #(java.util.Arrays/copyOfRange b (int %1) (int (+ %1 %2))))

(defn- gzip-entry?
  "Whether entry `e` is held to be served gzipped: a compressible type at
  least :gzip-min-size long, with its bytes in memory."
  [e opts]
  (boolean (and (:gzip? opts) (:bytes e) (gzip/compressible? (:content-type e))
                (>= (:size e) (:gzip-min-size opts)))))

(defn- gzip-body-response
  "Conditional response for the gzipped copy `gzb` of entry `e`, with headers
  `hs`. wrap-gzip around this strips -gz from If-None-Match before calling in,
  so the plain tag must revalidate the copy too."
  [req e hs base gzb]
  (let [gz-tag (gzip/gz-etag (:etag e))
        inm    (get-in req [:headers "if-none-match"])
        req    (if (and inm (files/none-match? inm (:etag e)))
                 (assoc-in req [:headers "if-none-match"] gz-tag)
                 req)]
    (files/conditional req {:status 200 :headers (assoc hs "Content-Encoding" "gzip") :body gzb}
                       (assoc base :size (alength ^bytes gzb) :etag gz-tag :slice (byte-slice gzb)))))

(defn- entry-response
  "The response for cache entry `e`: its bytes (or a gzipped copy, for a
  compressible entry and a client that takes gzip without a Range), or the
  File for one too large to hold; conditional (304/206/416) either way."
  [req e cc opts]
  (let [gz?   (gzip-entry? e opts)
        hs    (cond-> {"Content-Type" (:content-type e)}
                cc  (assoc "Cache-Control" cc)
                gz? (assoc "Vary" "Accept-Encoding"))
        rh    (:headers req)
        gzb   (when (and gz? (nil? (get rh "range")) (gzip/accepts-gzip? (get rh "accept-encoding")))
                (gzip-copy e (:plumeria/file-pool req)))
        base  {:mtime (:mtime e) :last-modified (:last-modified e)
               :size (:size e) :etag (:etag e)}]
    (cond
      gzb (gzip-body-response req e hs base gzb)
      (:bytes e) (files/conditional req {:status 200 :headers hs :body (:bytes e)}
                                    (assoc base :slice (byte-slice (:bytes e))))
      :else (let [f (:file e)]
              (files/conditional req {:status 200 :headers hs :body f}
                                 (assoc base :slice #(response/file-range f %1 %2)))))))

(defn wrap-static
  "Ring middleware serving the directory `root` (a path or java.io.File; it
  must exist, or this throws). A GET or HEAD for a file under it answers 200
  with Content-Type, ETag, Last-Modified and Accept-Ranges, or 304/206/416 as
  the request asks (plumeria.files/conditional). Anything else goes to
  `handler`: another method, a path outside :prefix, an unsafe path (`..`, an
  encoded / or backslash, a NUL, a dotfile other than /.well-known/, a symlink), or a
  missing file.

  opts:
    :prefix           mount point, e.g. \"/assets\" (default nil: /)
    :index-files      tried in order for a directory (default [\"index.html\"]);
                      a directory asked for without its slash gets a 301 to it
    :allow-symlinks?  follow symlinks that stay inside root (default false)
    :cache-control    nil (none), a String for every file, or a fn of the
                      path under root (\"css/app.3f9a.css\") answering a value
                      or nil
    :spa-fallback     a path under root, e.g. \"index.html\": a GET/HEAD the
                      handler answers 404, whose Accept has text/html and whose
                      last segment has no dot, gets that file (Cache-Control:
                      no-cache, unless a :cache-control fn answers for it)
    :mime-types       extension -> Content-Type, merged over default-mime-types
    :cache?           keep files in memory (default true); false stats and
                      reads every request
    :cache            a (new-cache) to share between mounts (default: one per
                      mount)
    :stat-window-ms   how long a cached file is trusted without a stat (1000)
    :max-cache-file-bytes  largest file held in memory (1 MiB); larger ones
                      are sent from disk, their metadata still cached
    :max-cache-bytes  memory cap for all held files (64 MiB)
    :max-cache-entries     entry cap (4096)
    :gzip?            keep a gzipped copy of held compressible files (text,
                      JSON, JS, SVG, XML) and send it to clients that take
                      gzip and ask no Range (default true)
    :gzip-min-size    smallest file worth gzipping (1024 bytes)

  A file counts as changed only when its size or modification time changes (as
  nginx's validators). A deploy that keeps both, such as a build that sets
  every mtime to one date (SOURCE_DATE_EPOCH), must touch changed files or use
  content-hashed names, or clients keep the old copy."
  [handler root opts]
  (let [opts      (-> (merge default-opts opts)
                      (update :mime-types #(merge default-mime-types %)))
        root-real (root-real-of root)
        fb        (when-let [p (:spa-fallback opts)]
                    (let [ss (vec (remove str/blank? (str/split p #"/")))
                          ^java.io.File f (resolve-file root-real ss opts)]
                      (when-not (and f (.isFile f))
                        (throw (IllegalArgumentException. (str "wrap-static: :spa-fallback is not a file under root: " p))))
                      {:file f :rel (str/join "/" ss)}))
        cc        (:cache-control opts)
        cache     (when (:cache? opts) (or (:cache opts) (new-cache)))]
    (letfn [(lookup [req]
              (if cache
                (let [r (when (#{:get :head} (:request-method req))
                          (request-segments (:uri req) (:prefix opts)))]
                  (when (map? r)
                    ;; the root is in the key: a cache shared by two mounts
                    ;; must not answer one root's file for the other's path
                    (cached-locate cache (str root-real "\u0000" (str/join "/" (:segments r))
                                              (when (:dir? r) "/"))
                                   req root-real opts)))
                (locate req root-real opts)))
            (served [req hit]
              (cond
                (:redirect hit) {:status 301 :headers {"Location" (:redirect hit)} :body ""}
                (:entry hit) (entry-response req (:entry hit) (cache-control-for cc (:rel (:entry hit))) opts)
                hit (file-response req (:file hit) (cache-control-for cc (:rel hit)) opts)))
            (fallback [req resp]
              (if (and fb (map? resp) (= 404 (:status resp)) (spa-request? req))
                (file-response req (:file fb)
                               (or (when (and (not (string? cc)) (ifn? cc)) (cc (:rel fb))) "no-cache")
                               opts)
                resp))]
      ;; both Ring arities (F.13b); the 3-arity's lookup still runs on the
      ;; calling fiber, as the 1-arity's does
      (fn
        ([req]
         (or (served req (lookup req)) (fallback req (handler req))))
        ([req respond raise]
         (if-let [r (try (served req (lookup req)) (catch Throwable e (raise e) ::raised))]
           (when-not (= r ::raised) (respond r))
           (handler req
                    (fn [resp] (response/respond-with #(fallback req resp) respond raise))
                    raise)))))))
