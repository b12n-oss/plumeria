(ns routed-server
  "Demo: routing + JSON on http-listen.
    jolt -m routed-server"
  (:require [plumeria.core :as http]
            [plumeria.router :as r]
            [plumeria.response :as resp]))

(defn -main [& _]
  (println "routed server on 18090")
  (http/http-listen 18090
                    (r/router
                     [(r/GET "/"     (fn [_]   {:status 200 :body "home\n"}))
                      (r/GET "/json" (fn [_]   (resp/json {:ok true :items [1 2 3]})))
                      (r/POST "/echo" (fn [req] {:status 200 :body (slurp (:body req))}))]))
  ;; http-listen returns at once (the server runs on fibers); keep the process up
  @(promise))
