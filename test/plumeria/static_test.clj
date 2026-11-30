(ns plumeria.static-test
  "F.15: plumeria.static, paths and mime types, then wrap-static over a real
  server (index files, redirects, Cache-Control, SPA fallback, the cache)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [jolt.fibers :as fibers]
            [plumeria.core :as http]
            [plumeria.gzip :as gzip]
            [plumeria.static :as static]
            [plumeria.test-client :as client]))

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
  ;; truncated escapes and a .well-known that isn't the first segment
  (doseq [u ["/%" "/%4" "/a%" "/a%4" "/a/.well-known/x" "/.well-known/.env"]]
    (is (= :unsafe (segs u)) u))
  (is (= ["A"] (path-of (segs "/%41"))))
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

;; ---- wrap-static over a real server (Task 6) ----

(defn- inner [req]
  (if (= "/api/ping" (:uri req)) {:status 200 :body "pong"} {:status 404 :body "nf"}))

(defn- serve [opts] (http/run-server (static/wrap-static inner root (merge {:cache? false} opts)) {:port 0 :idle-ms 5000}))
(def ^:private plain (serve {}))

(defn- fetch
  ([srv path] (fetch srv path ""))
  ([srv path extra] (fetch srv "GET" path extra))
  ([srv method path extra]
   (let [[s in] (client/open (:port srv))]
     (client/send! s (str method " " path " HTTP/1.1\r\nHost: x\r\n" extra "\r\n"))
     (let [r (client/read-response in (= "HEAD" method))]
       (client/close s)
       (assoc r :text (String. ^bytes (:body r) "UTF-8"))))))

(defn- hv [r name] (client/head-value (:head r) name))

(deftest serves-a-file
  (let [r (fetch plain "/a.txt")]
    (is (= 200 (:status r)))
    (is (= "alpha" (:text r)))
    (is (= "text/plain; charset=utf-8" (hv r "content-type")))
    (is (some? (hv r "etag")))
    (is (some? (hv r "last-modified")))
    (is (= "bytes" (hv r "accept-ranges")))))

(deftest encoded-names-serve
  (is (= "cafe" (:text (fetch plain "/caf%C3%A9.txt"))))
  (is (= "body{}" (:text (fetch plain "/a%20b.css"))))
  (is (= "nf" (:text (fetch plain "/%zz")))))

(deftest query-string-ignored
  (is (= "alpha" (:text (fetch plain "/a.txt?v=3")))))

(deftest range-through-static
  (let [r (fetch plain "/a.txt" "Range: bytes=0-1\r\n")]
    (is (= 206 (:status r)))
    (is (= "al" (:text r)))))

(deftest revalidation-through-static
  (let [tag (hv (fetch plain "/a.txt") "etag")]
    (is (= 304 (:status (fetch plain "/a.txt" (str "If-None-Match: " tag "\r\n")))))))

(deftest index-and-redirect
  (is (= "<h1>home</h1>" (:text (fetch plain "/"))))
  (is (= "<h1>docs</h1>" (:text (fetch plain "/docs/"))))
  (let [r (fetch plain "/docs")]
    (is (= 301 (:status r)))
    (is (= "/docs/" (hv r "location"))))
  (is (= "/docs/?x=1" (hv (fetch plain "/docs?x=1") "location"))))

(deftest falls-through
  (is (= [404 "nf"] ((juxt :status :text) (fetch plain "/missing"))))
  (is (= [404 "nf"] ((juxt :status :text) (fetch plain "/.env"))))
  (is (= [404 "nf"] ((juxt :status :text) (fetch plain "/../a.txt"))))
  (is (= [404 "nf"] ((juxt :status :text) (fetch plain "/outside-link"))))
  (is (= "nf" (:text (fetch plain "POST" "/a.txt" "Content-Length: 0\r\n"))))
  (is (= "pong" (:text (fetch plain "/api/ping")))))

(deftest head-gets-headers
  (let [r (fetch plain "HEAD" "/a.txt" "")]
    (is (= 200 (:status r)))
    (is (= "5" (hv r "content-length")))))

(deftest prefix-mount
  (let [srv (serve {:prefix "/assets"})]
    (is (= "alpha" (:text (fetch srv "/assets/a.txt"))))
    (is (= "nf" (:text (fetch srv "/a.txt"))))
    (is (= "/assets/" (hv (fetch srv "/assets") "location")))
    (http/stop-server srv)))

(deftest cache-control-forms
  (let [a (serve {:cache-control "public, max-age=60"})
        b (serve {:cache-control (fn [p] (when (str/ends-with? p ".css") "immutable"))})]
    (is (= "public, max-age=60" (hv (fetch a "/a.txt") "cache-control")))
    (is (= "immutable" (hv (fetch b "/a%20b.css") "cache-control")))
    (is (nil? (hv (fetch b "/a.txt") "cache-control")))
    (http/stop-server a) (http/stop-server b)))

(deftest spa-fallback
  (let [srv (serve {:spa-fallback "index.html" :cache-control "public, max-age=31536000, immutable"})
        html "Accept: text/html,*/*\r\n"]
    (let [r (fetch srv "/settings/profile" html)]
      (is (= 200 (:status r)))
      (is (= "<h1>home</h1>" (:text r)))
      (is (= "no-cache" (hv r "cache-control"))))
    (is (= "nf" (:text (fetch srv "/settings/profile" "Accept: application/json\r\n"))))
    (is (= "nf" (:text (fetch srv "/missing.js" html))))
    (is (= "pong" (:text (fetch srv "/api/ping" html))))
    (is (= "public, max-age=31536000, immutable" (hv (fetch srv "/a.txt") "cache-control")))
    (is (= "nf" (:text (fetch plain "/settings/profile" html))))
    (http/stop-server srv)))

(deftest spa-fallback-fn-cache-control
  (let [srv (serve {:spa-fallback "index.html" :cache-control (fn [p] (when (= p "index.html") "max-age=5"))})]
    (is (= "max-age=5" (hv (fetch srv "/deep/link" "Accept: text/html\r\n") "cache-control")))
    (http/stop-server srv)))

(deftest bad-root-throws
  (is (thrown? IllegalArgumentException (static/wrap-static inner (java.io.File. base "nope") {})))
  (is (thrown? IllegalArgumentException (static/wrap-static inner (java.io.File. root "a.txt") {})))
  (is (thrown? IllegalArgumentException (static/wrap-static inner root {:spa-fallback "no-such.html"}))))

;; ---- the in-memory cache and gzip copies (Task 7) ----

(def ^:private croot (mkdir! (java.io.File. base "cached")))

(defn- cserve [c opts]
  (http/run-server (static/wrap-static inner croot (merge {:cache c} opts)) {:port 0 :idle-ms 5000}))

(defn- text-of [n ch] (apply str (repeat n ch)))

(deftest cache-hit-skips-disk
  (let [c (static/new-cache) srv (cserve c {:stat-window-ms 60000})
        f (write! croot "hit.txt" "AAAA")
        t (.lastModified f)]
    (is (= "AAAA" (:text (fetch srv "/hit.txt"))))
    (spit f "BBBB")
    (.setLastModified f t)
    (is (= "AAAA" (:text (fetch srv "/hit.txt"))))
    (is (= {:entries 1 :bytes 4} (static/cache-stats c)))
    (http/stop-server srv)))

(deftest stat-window-renews
  (let [c (static/new-cache) srv (cserve c {:stat-window-ms 0})
        f (write! croot "renew.txt" "old")]
    (is (= "old" (:text (fetch srv "/renew.txt"))))
    (spit f "newer")
    (.setLastModified f (+ (.lastModified f) 5000))
    (is (= "newer" (:text (fetch srv "/renew.txt"))))
    (http/stop-server srv)))

(deftest vanished-file-dropped
  (let [c (static/new-cache) srv (cserve c {:stat-window-ms 0})
        f (write! croot "gone.txt" "here")]
    (is (= "here" (:text (fetch srv "/gone.txt"))))
    (.delete f)
    (is (= "nf" (:text (fetch srv "/gone.txt"))))
    (is (= 0 (:entries (static/cache-stats c))))
    (http/stop-server srv)))

(deftest caps-evict
  (let [c (static/new-cache) srv (cserve c {:max-cache-bytes 3000})]
    (doseq [n ["e1.txt" "e2.txt" "e3.txt"]]
      (write! croot n (text-of 1200 "e"))
      (is (= 1200 (count (:text (fetch srv (str "/" n)))))))
    (is (= {:entries 2 :bytes 2400} (static/cache-stats c)))
    (http/stop-server srv)))

(deftest big-file-not-held
  (let [c (static/new-cache) srv (cserve c {:max-cache-file-bytes 100})]
    (write! croot "big.txt" (text-of 256 "b"))
    (is (= 256 (count (:text (fetch srv "/big.txt")))))
    (is (= 0 (:bytes (static/cache-stats c))))
    (let [r (fetch srv "/big.txt" "Range: bytes=0-9\r\n")]
      (is (= 206 (:status r)))
      (is (= "bbbbbbbbbb" (:text r))))
    (http/stop-server srv)))

(deftest fill-on-pool
  (write! croot "pool.txt" "pooled")
  (let [orig @#'plumeria.static/read-file-bytes
        seen (atom [])]
    (with-redefs [plumeria.static/read-file-bytes
                  (fn [f size]
                    (swap! seen conj (some-> (fibers/current-fiber) fibers/pool-of fibers/pool-name))
                    (orig f size))]
      (let [srv (cserve (static/new-cache) {})]
        (is (= "pooled" (:text (fetch srv "/pool.txt"))))
        (http/stop-server srv))
      (is (= [:plumeria-file] @seen))
      (reset! seen [])
      (let [h (static/wrap-static inner croot {:cache (static/new-cache)})
            r (h {:request-method :get :uri "/pool.txt" :headers {}})]
        (is (= 200 (:status r)))
        (is (= [nil] @seen))))))

(defn- gunzip ^String [^bytes b]
  (with-open [in (java.util.zip.GZIPInputStream. (java.io.ByteArrayInputStream. b))]
    (slurp in)))

(deftest gzip-copy
  (let [c (static/new-cache) srv (cserve c {})
        css (str/join (map #(str ".c" % "{color:red}\n") (range 300)))
        _ (write! croot "site.css" css)
        _ (write! croot "small.css" (text-of 500 "s"))
        _ (write! croot "pic.png" (text-of 4000 "p"))
        ae "Accept-Encoding: gzip\r\n"
        g (fetch srv "/site.css" ae)
        tag (hv g "etag")]
    (is (> (count css) 4000))
    (is (= "gzip" (hv g "content-encoding")))
    (is (= css (gunzip (:body g))))
    (is (str/ends-with? tag "-gz\""))
    (is (= "accept-encoding" (str/lower-case (hv g "vary"))))
    (is (= 304 (:status (fetch srv "/site.css" (str ae "If-None-Match: " tag "\r\n")))))
    (let [plain (fetch srv "/site.css")]
      (is (nil? (hv plain "content-encoding")))
      (is (= css (:text plain)))
      (is (= "accept-encoding" (str/lower-case (hv plain "vary")))))
    (let [r (fetch srv "/site.css" (str ae "Range: bytes=0-9\r\n"))]
      (is (= 206 (:status r)))
      (is (nil? (hv r "content-encoding")))
      (is (= (subs css 0 10) (:text r))))
    (is (nil? (hv (fetch srv "/small.css" ae) "content-encoding")))
    (is (nil? (hv (fetch srv "/pic.png" ae) "content-encoding")))
    (http/stop-server srv)))

(deftest concurrent-first-fill
  (let [c (static/new-cache) srv (cserve c {})
        body (text-of 50000 "z")
        _ (write! croot "race.txt" body)
        ps (vec (for [_ (range 8)]
                  (let [p (promise)]
                    (fibers/spawn (fn [] (deliver p (try (:text (fetch srv "/race.txt")) (catch Exception e e)))))
                    p)))
        got (mapv #(deref % 5000 :timeout) ps)]
    (is (every? #(= body %) got))
    (is (= {:entries 1 :bytes 50000} (static/cache-stats c)))
    (http/stop-server srv)))

(deftest cache-off
  (let [srv (cserve nil {:cache? false})
        f (write! croot "off.txt" "1111")
        t (.lastModified f)]
    (is (= "1111" (:text (fetch srv "/off.txt"))))
    (spit f "2222")
    (.setLastModified f t)
    (is (= "2222" (:text (fetch srv "/off.txt"))))
    (http/stop-server srv)))


;; ---- final-review fixes ----

(deftest shared-cache-keeps-roots-apart
  (let [r1 (mkdir! (java.io.File. base "mount1")) r2 (mkdir! (java.io.File. base "mount2"))
        _  (write! r1 "app.js" "ONE") _ (write! r2 "app.js" "TWO")
        c  (static/new-cache)
        h  (static/wrap-static (static/wrap-static inner r2 {:prefix "/b" :cache c}) r1 {:prefix "/a" :cache c})
        get-text #(slurp (:body (h {:request-method :get :uri % :headers {}})))]
    (is (= "ONE" (get-text "/a/app.js")))
    (is (= "TWO" (get-text "/b/app.js")))
    (is (= 2 (:entries (static/cache-stats c))))))

(deftest wrap-gzip-around-static-keeps-304
  (let [srv (http/run-server (gzip/wrap-gzip (static/wrap-static inner croot {:cache (static/new-cache)}))
                             {:port 0 :idle-ms 5000})
        css (str/join (map #(str ".g" % "{color:blue}\n") (range 300)))
        _   (write! croot "gzc.css" css)
        ae  "Accept-Encoding: gzip\r\n"
        g   (fetch srv "/gzc.css" ae)
        tag (hv g "etag")]
    (is (= "gzip" (hv g "content-encoding")))
    (is (str/ends-with? tag "-gz\""))
    (is (not (str/ends-with? tag "-gz-gz\"")))
    (let [r (fetch srv "/gzc.css" (str ae "If-None-Match: " tag "\r\n"))]
      (is (= 304 (:status r)))
      (is (= tag (hv r "etag"))))
    (http/stop-server srv)))

(let [{:keys [fail error]} (run-tests 'plumeria.static-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
