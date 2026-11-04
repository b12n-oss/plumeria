(ns bench.server
  "A minimal Ring server on Undertow (JVM) serving the same two endpoints as
  examples/bench_server.clj, the reference the benchmark compares plumeria
  against. Trimmed from jolt-lang/ring-chez-adapter's
  benchmark/minimal-ring-undertow (EPL-2.0), without its SSE and WebSocket
  routes.

    cd benchmark/minimal-ring-undertow && clojure -M:run   ; PORT=8080"
  (:require [ring.adapter.undertow :refer [run-undertow]]))

(def ^:const plaintext-body "Hello, World!")
(def ^:const json-body "{\"message\":\"Hello, World!\"}")

(defn app
  [{:keys [uri request-method]}]
  (case [request-method uri]
    [:get "/plaintext"] {:status 200
                         :headers {"Content-Type" "text/plain"}
                         :body plaintext-body}
    [:get "/json"] {:status 200
                    :headers {"Content-Type" "application/json"}
                    :body json-body}
    {:status 404
     :headers {"Content-Type" "text/plain"}
     :body "not found"}))

(defn -main
  [& _args]
  (let [port (Long/parseLong (or (System/getenv "PORT") "8080"))]
    (println "listening on 127.0.0.1:" port)
    (run-undertow app {:host "127.0.0.1" :port port})))
