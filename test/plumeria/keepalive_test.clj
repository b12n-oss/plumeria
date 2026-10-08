(ns plumeria.keepalive-test
  "Phase-4 gate: two requests on ONE connection (keep-alive), the second
  Connection: close. The second request's bytes are pipelined in the same send,
  so this also exercises the conn reader's leftover-bytes handling across the
  keep-alive loop."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.test-client :as client]
            [clojure.string :as str]))

(def ^:const PORT 18097)

(deftest two-requests-one-connection
  (future (http/http-listen PORT (fn [req] {:status 200 :body (str "path=" (:path req))})
                            {:idle-ms 5000}))
  (Thread/sleep 400)                                   ; let it bind
  (let [fd (client/connect "127.0.0.1" PORT)]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "GET /a HTTP/1.1\r\nHost: x\r\n\r\n"
                          "GET /b HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/includes? resp "path=/a"))
      (is (str/includes? resp "path=/b")))))

(deftest render-failure-does-not-keep-alive
  ;; When a handler's response can't render (non-map :headers -> render throws),
  ;; write-resp! sends a 500/Connection: close fallback. Even though the request
  ;; was HTTP/1.1 keep-alive, the loop must NOT serve the pipelined /b — the wire
  ;; said close (regression guard for the render-failure/keep desync).
  (future (http/http-listen (+ PORT 2)
                            (fn [req] (if (= "/a" (:path req))
                                        {:status 200 :headers "oops"}        ; render THROWS
                                        {:status 200 :body (str "served " (:path req))}))
                            {:idle-ms 5000}))
  (Thread/sleep 400)
  (let [fd (client/connect "127.0.0.1" (+ PORT 2))]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "GET /a HTTP/1.1\r\nHost: x\r\n\r\n"
                          "GET /b HTTP/1.1\r\nHost: x\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/includes? resp "500"))                  ; got the 500 fallback
      (is (not (str/includes? resp "served /b"))))))   ; /b NOT served -> connection closed

;; ALWAYS exit (the server future never returns) — 0 on success, 1 on failure.
(let [{:keys [fail error]} (run-tests 'plumeria.keepalive-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
