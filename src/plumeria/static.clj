(ns plumeria.static
  "Serve a directory (F.15): wrap-static resolves a request path safely under a
  root, answers files with a content type, validators, 304/206/416 (through
  plumeria.files/conditional), index files and an optional SPA fallback, and
  keeps small files in memory with a gzipped copy of text. Anything it doesn't
  serve (another method, a path outside the mount, an unsafe path, a missing
  file) goes to the wrapped handler, so a traversal attempt looks exactly like
  a miss."
  (:require [clojure.string :as str]))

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
          (let [c (.charAt s i)]
            (if (= \% c)
              (let [ok? (< (+ i 2) n)
                    hi  (when ok? (hex-digit (.charAt s (inc i))))
                    lo  (when ok? (hex-digit (.charAt s (+ i 2))))]
                (if (and ok? (>= hi 0) (>= lo 0))
                  (do (.write out (int (+ (* 16 hi) lo))) (recur (+ i 3)))
                  nil))
              (let [bs (.getBytes (str c) "UTF-8")]
                (.write out bs 0 (alength bs))
                (recur (inc i))))))))))

(defn- unsafe-segment? [^String seg first?]
  (or (= "" seg) (= "." seg) (= ".." seg)
      (str/includes? seg "/") (str/includes? seg "\\") (str/includes? seg "\u0000")
      ;; .env, .git/config: mounting a project directory must not serve them;
      ;; /.well-known/ (ACME, security.txt) stays reachable
      (and (str/starts-with? seg ".") (not (and first? (= ".well-known" seg))))))

(defn request-segments
  "The request path `uri` (no query) under the mount `prefix` (nil mounts at
  /): nil when it isn't under the prefix, :unsafe when it must not be resolved,
  else {:segments [decoded ...] :dir? bool}, :dir? true when the path ends in
  a slash. \"/assets\" with prefix \"/assets\" is the mount's root without its
  slash ({:segments [] :dir? false})."
  [^String uri prefix]
  (let [raw (cond
              (str/blank? prefix) uri
              (= uri prefix) ""
              (str/starts-with? uri (str prefix "/")) (subs uri (count prefix))
              :else nil)]
    (when raw
      (let [dir?  (or (str/ends-with? raw "/") (and (str/blank? prefix) (= "" raw)))
            inner (-> raw (str/replace #"^/" "") (str/replace #"/$" ""))
            parts (if (= "" inner) [] (str/split inner #"/" -1))]
        (if (some #(= "" %) parts)
          :unsafe
          (let [decoded (mapv decode-segment parts)]
            (if (or (some nil? decoded)
                    (some true? (map-indexed (fn [i s] (unsafe-segment? s (zero? i))) decoded)))
              :unsafe
              {:segments decoded :dir? dir?})))))))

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
