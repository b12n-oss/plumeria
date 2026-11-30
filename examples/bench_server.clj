(ns bench-server
  "Benchmark server: the same bare handler as benchmark/minimal-ring-undertow
  and minimal-ring-jetty (and ring-chez-adapter's bench), so what benchmark/run.sh
  measures is the server, not a middleware stack.

    jolt -m bench-server        ; PORT=8081 to override
                                ; PLUMERIA_TLS_DIR=test/resources/tls adds HTTPS on 8444

  GET /plaintext and GET /json are the ab endpoints. For the large-transfer
  cells (BIG=1 benchmark/run.sh): GET /big answers a fixed 32 MB body, POST
  /upload counts a streamed body (F.12, nothing held in memory) and POST
  /upload-buffered counts a body read whole before the handler (the P.2 path).

  For the gzip cells (GZIP=1 benchmark/run.sh), plumeria only: GET /page
  answers a fixed 12.6 KB JSON body as is, and GET /page-gz answers the same body
  through plumeria.gzip/wrap-gzip. Only /page-gz has middleware, so the bare
  routes above still measure the server alone.

  For the static cells (STATIC=1 benchmark/run.sh), plumeria only: with
  PLUMERIA_STATIC_DIR set, the app is wrapped in plumeria.static/wrap-static
  mounted at /static over that directory; PLUMERIA_FILE_THREADS sets
  :file-threads (the disk pool's size)."
  (:require [clojure.string :as str]
            [jolt.fibers :as fib]
            [plumeria.core :as http]
            [plumeria.gzip :as gzip]
            [plumeria.static :as static]))

(def ^:const plaintext-body "Hello, World!")
(def ^:const json-body "{\"message\":\"Hello, World!\"}")
(def ^:const big-size (* 32 1024 1024))
;; built on first use, so the ab cells don't run with 32 MB live that the
;; reference servers don't hold
(def big-body (delay (byte-array big-size (byte 97))))
;; 160 records of about 100 bytes: a JSON API page, compressible as such pages
;; usually are
(def page-body
  (str "["
       (str/join ","
                 (for [i (range 160)]
                   (str "{\"id\":" i ",\"name\":\"item-" i "\",\"price\":" (* i 3)
                        ".99,\"tags\":[\"alpha\",\"beta\"],\"active\":true}")))
       "]"))

(defn- page [_request]
  {:status 200
   :headers {"Content-Type" "application/json"}
   :body page-body})

(def ^:private page-gz (gzip/wrap-gzip page))

(defn- count-bytes
  "Read a streamed body to its end through a 64 KB buffer; the bytes read."
  [^java.io.InputStream in]
  (let [buf (byte-array 65536)]
    (loop [n 0]
      (let [r (.read in buf 0 65536)]
        (if (neg? r) n (recur (+ n r)))))))

(defn app [request]
  (case [(:request-method request) (:uri request)]
    [:get "/plaintext"] {:status 200
                         :headers {"Content-Type" "text/plain"}
                         :body plaintext-body}
    [:get "/json"] {:status 200
                    :headers {"Content-Type" "application/json"}
                    :body json-body}
    [:get "/page"] (page request)
    [:get "/page-gz"] (page-gz request)
    [:get "/big"] {:status 200
                   :headers {"Content-Type" "application/octet-stream"}
                   :body @big-body}
    [:post "/upload"] {:status 200
                       :headers {"Content-Type" "text/plain"}
                       :body (str "count " (count-bytes (:body request)) "\n")}
    [:post "/upload-buffered"] {:status 200
                                :headers {"Content-Type" "text/plain"}
                                :body (str "count " (count-bytes (:body request)) "\n")}
    {:status 404
     :headers {"Content-Type" "text/plain"}
     :body "not found"}))

(defn -main [& _]
  ;; PLUMERIA_CARRIERS=n: the fiber carrier count, read once at the first
  ;; spawn, so it is set before the server starts any fiber
  (when-let [n (some-> (System/getenv "PLUMERIA_CARRIERS") not-empty Long/parseLong)]
    (fib/set-carrier-count! n))
  (let [port   (Long/parseLong (or (System/getenv "PORT") "8081"))
        dir    (System/getenv "PLUMERIA_STATIC_DIR")
        ft     (some-> (System/getenv "PLUMERIA_FILE_THREADS") Long/parseLong)
        ;; PLUMERIA_HANDLER_POOL=n (A.3): every request's handler and body on
        ;; an n-carrier :handler-pool, to measure the hop
        hpool  (some-> (System/getenv "PLUMERIA_HANDLER_POOL") not-empty Long/parseLong)
        ;; HANDLER_MS=n (A.2): :handler-ms n, to measure the deadline's cost
        hms    (some-> (System/getenv "HANDLER_MS") not-empty Long/parseLong)
        server (http/run-server (if dir (static/wrap-static app dir {:prefix "/static"}) app)
                                {:port port
                                 :file-threads ft
                                 :handler-pool (when hpool {:size hpool})
                                 :handler-ms hms
                                     ;; /upload streams its body (F.12): any size
                                     ;; up to :max-stream-body, nothing held;
                                     ;; /upload-buffered reads it whole, so the
                                     ;; 10 MiB default cap is raised for the 32 MB cell
                                     :stream-body (fn [req] (= "/upload" (:uri req)))
                                     :max-body (* 64 1024 1024)})]
    (println "listening on 127.0.0.1:" (:port server) "carriers:" (fib/carrier-count))
    ;; PLUMERIA_TLS_DIR (F.7): a second server, HTTPS only, on PLUMERIA_TLS_PORT
    ;; (default 8444; 0 for any free port) with that dir's a-cert.pem/a-key.pem
    (when-let [tls-dir (System/getenv "PLUMERIA_TLS_DIR")]
      (let [tls-port (Long/parseLong (or (System/getenv "PLUMERIA_TLS_PORT") "8444"))
            tls      (http/run-server app {:port tls-port
                                           :tls {:certs [{:cert (str tls-dir "/a-cert.pem")
                                                          :key  (str tls-dir "/a-key.pem")}]}})]
        (println "tls listening on 127.0.0.1:" (:port tls))))
    ;; run-server returns at once (the server runs on fibers); keep the process up
    @(promise)))
