(ns micro
  "Micro-benchmark of plumeria's per-request work: the parser and renderer on
  ab's keep-alive request, one line per fn, microseconds per call (warmed).
  It complements benchmark/run.sh: run.sh says how fast a whole request is,
  this says where the time goes.

    jolt bench-micro        ; or: JOLT_PWD=$PWD jolt run $PWD/benchmark/micro.clj"
  (:require [jolt.profile :as prof]
            [plumeria.parse :as parse]
            [plumeria.response :as response]))

;; exactly what ab -k sends
(def head "GET /plaintext HTTP/1.0\r\nConnection: Keep-Alive\r\nHost: 127.0.0.1:8081\r\nUser-Agent: ApacheBench/2.3\r\nAccept: */*")
(def resp {:status 200 :headers {"Content-Type" "text/plain"} :body "Hello, World!"})

(def ^:const warm 3000)
(def ^:const n 50000)

(defn- us-per-call [f]
  (dotimes [_ warm] (f))
  (/ (* 1000.0 (:real-ms (prof/measure (dotimes [_ n] (f))))) n))

(defn- row [label f]
  (println (format "%-18s %7.2f us" label (us-per-call f))))

(defn -main [& _]
  (row "parse-head" #(parse/parse-head head))
  (row "frame-body" #(parse/frame-body head))
  (row "connection-tokens" #(parse/connection-tokens head))
  (when-let [analyze (resolve 'plumeria.parse/analyze)]
    (row "analyze" #(analyze head)))
  (row "render-bytes" #(response/render-bytes resp "keep-alive" false))
  (row "dropped-headers" #(response/dropped-headers (:headers resp)))
  (System/exit 0))

(-main)
