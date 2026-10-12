(ns hello-server
  "Demo HTTP server on plumeria.core/http-listen. Run it with:

    jolt -m hello-server

  then `curl http://127.0.0.1:18090/anything`. See script/smoke.sh for the
  automated round-trip gate."
  (:require [plumeria.core :as http]))

(defn- count-bytes
  "Read a streamed body to its end through a 64 KB buffer; the bytes read."
  [^java.io.InputStream in]
  (let [buf (byte-array 65536)]
    (loop [n 0]
      (let [r (.read in buf 0 65536)]
        (if (neg? r) n (recur (+ n r)))))))

(defn -main [& _]
  (println "listening on 18090")
  (http/http-listen 18090
                    (fn [req]
                      (if (= "/count" (:uri req))
                        {:status 200
                         :headers {"Content-Type" "text/plain"}
                         :body (str "count " (count-bytes (:body req)) "\n")}
                        {:status 200
                         :headers {"Content-Type" "text/plain"}
                         :body (str "hello from jolt http — you asked for " (:uri req) "\n")}))
                    ;; /count streams its body (F.12): an upload of any size up to
                    ;; :max-stream-body is counted without being held in memory
                    {:stream-body (fn [req] (= "/count" (:uri req)))})
  ;; http-listen returns at once (the server runs on fibers); keep the process up
  @(promise))
