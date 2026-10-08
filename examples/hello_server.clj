(ns hello-server
  "Demo HTTP server on plumeria.core/http-listen. Run it with:

    jolt -m hello-server

  then `curl http://127.0.0.1:18090/anything`. See script/smoke.sh for the
  automated round-trip gate."
  (:require [plumeria.core :as http]))

(defn -main [& _]
  (println "listening on 18090")
  (http/http-listen 18090
                    (fn [req]
                      {:status 200
                       :headers {"Content-Type" "text/plain"}
                       :body (str "hello from jolt http — you asked for " (:path req) "\n")}))
  ;; http-listen returns at once (the server runs on fibers); keep the process up
  @(promise))
