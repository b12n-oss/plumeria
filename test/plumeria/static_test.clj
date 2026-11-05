(ns plumeria.static-test
  "F.15: plumeria.static, paths and mime types, then wrap-static over a real
  server (index files, redirects, Cache-Control, SPA fallback, the cache)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [plumeria.static :as static]))

(def ^:private no-attrs (into-array java.nio.file.attribute.FileAttribute []))

(defn- mkdir! ^java.io.File [^java.io.File f] (.mkdirs f) f)
(defn- write! [^java.io.File dir path content]
  (let [f (java.io.File. dir ^String path)]
    (mkdir! (.getParentFile f))
    (spit f content)
    f))
(defn- symlink! [^java.io.File dir name target]
  (java.nio.file.Files/createSymbolicLink (.toPath (java.io.File. dir ^String name))
                                          (.toPath (java.io.File. ^String target)) no-attrs))

(def ^:private base (.toFile (java.nio.file.Files/createTempDirectory "plumeria-static" no-attrs)))
(def ^:private root (mkdir! (java.io.File. base "site")))
(def ^:private sibling (mkdir! (java.io.File. base "site2")))
(write! root "index.html" "<h1>home</h1>")
(write! root "a.txt" "alpha")
(write! root "café.txt" "cafe")
(write! root "a b.css" "body{}")
(write! root "docs/index.html" "<h1>docs</h1>")
(write! root ".env" "SECRET=1")
(write! root ".well-known/x.txt" "wk")
(write! sibling "secret.txt" "nope")
(symlink! root "inside-link" (.getPath (java.io.File. root "a.txt")))
(symlink! root "outside-link" "/etc/hosts")

(def ^:private root-real
  (.toRealPath (.toPath root) (into-array java.nio.file.LinkOption [])))

(defn- segs [uri & [prefix]] (static/request-segments uri prefix))
(defn- path-of [r] (if (map? r) (:segments r) r))

(deftest segments-safe-and-unsafe
  (is (= ["a.txt"] (path-of (segs "/a.txt"))))
  (is (= ["café.txt"] (path-of (segs "/caf%C3%A9.txt"))))
  (is (= ["a b.css"] (path-of (segs "/a%20b.css"))))
  (is (= [] (path-of (segs "/"))))
  (is (= ["docs"] (path-of (segs "/docs/"))))
  (is (:dir? (segs "/docs/")))
  (is (not (:dir? (segs "/docs"))))
  (doseq [u ["/../x" "/%2e%2e/x" "/a/%2E%2E/b" "/a%2fb" "/a%2Fb" "/a%5cb" "/a\\b" "/a%00" "/.env"
             "/x/.git/config" "/a//b" "/%zz" "/./a.txt" "/a/%2e/b"]]
    (is (= :unsafe (segs u)) u))
  (is (= [".well-known" "x.txt"] (path-of (segs "/.well-known/x.txt"))))
  (is (= ["a.txt"] (path-of (segs "/assets/a.txt" "/assets"))))
  (is (nil? (segs "/assetsx/a.txt" "/assets")))
  (is (nil? (segs "/other" "/assets"))))

(deftest resolve-cases
  (let [res (fn [ss & [o]] (static/resolve-file root-real ss (or o {})))]
    (is (= "alpha" (slurp (res ["a.txt"]))))
    (is (.isDirectory ^java.io.File (res ["docs"])))
    (is (nil? (res ["missing"])))
    (is (nil? (res ["outside-link"])))
    (is (nil? (res ["outside-link"] {:allow-symlinks? true})))
    (is (nil? (res ["inside-link"])))
    (is (= "alpha" (slurp (res ["inside-link"] {:allow-symlinks? true}))))
    (is (nil? (res [".." "site2" "secret.txt"])))))

(deftest sibling-dir-not-under-root
  ;; site2 shares site's string prefix; resolving against site must not reach it
  (let [r2 (.toRealPath (.toPath sibling) (into-array java.nio.file.LinkOption []))]
    (is (some? (static/resolve-file r2 ["secret.txt"] {})))
    (is (not (str/starts-with? (str r2 "/") (str root-real "/"))))))

(deftest content-type-table
  (let [mt static/default-mime-types]
    (is (= "text/html; charset=utf-8" (static/content-type "a.HTML" mt)))
    (is (= "text/javascript; charset=utf-8" (static/content-type "x.js" mt)))
    (is (= "video/mp4" (static/content-type "v.mp4" mt)))
    (is (= "audio/mpeg" (static/content-type "s.mp3" mt)))
    (is (= "application/octet-stream" (static/content-type "noext" mt)))
    (is (= "x/y" (static/content-type "a.foo" (merge mt {"foo" "x/y"}))))))

;; MORE-TESTS

(let [{:keys [fail error]} (run-tests 'plumeria.static-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
