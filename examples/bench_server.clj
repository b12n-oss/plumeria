(ns bench-server
  "Benchmark server: the same bare handler as benchmark/minimal-ring-undertow
  and minimal-ring-jetty (and ring-chez-adapter's bench), so what benchmark/run.sh
  measures is the server, not a middleware stack.

    jolt -m bench-server        ; PORT=8081 to override

  GET /plaintext and GET /json are the ab endpoints. GET /big answers a fixed
  32 MB body and POST /upload counts a streamed body, for the large-transfer
  cells (BIG=1 benchmark/run.sh)."
  (:require [plumeria.core :as http]))

(def ^:const plaintext-body "Hello, World!")
(def ^:const json-body "{\"message\":\"Hello, World!\"}")
(def ^:const big-size (* 32 1024 1024))
(def big-body (byte-array big-size (byte 97)))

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
    [:get "/big"] {:status 200
                   :headers {"Content-Type" "application/octet-stream"}
                   :body big-body}
    [:post "/upload"] {:status 200
                       :headers {"Content-Type" "text/plain"}
                       :body (str "count " (count-bytes (:body request)) "\n")}
    {:status 404
     :headers {"Content-Type" "text/plain"}
     :body "not found"}))

(defn -main [& _]
  (let [port   (Long/parseLong (or (System/getenv "PORT") "8081"))
        server (http/run-server app {:port port
                                     ;; /upload streams its body (F.12): any size
                                     ;; up to :max-stream-body, nothing held
                                     :stream-body (fn [req] (= "/upload" (:uri req)))})]
    (println "listening on 127.0.0.1:" (:port server))
    ;; run-server returns at once (the server runs on fibers); keep the process up
    @(promise)))
