(ns plumeria.keepalive-test
  "Phase-4 gate: two requests on ONE connection (keep-alive), the second
  Connection: close. The second request's bytes are pipelined in the same send,
  so this also exercises the conn reader's leftover-bytes handling across the
  keep-alive loop."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.router :as r]
            [plumeria.test-client :as client]
            [clojure.string :as str]))

(def ^:const PORT 18097)
(def ^:const HEAD-PORT 18140)                          ; clear of every other test's ports
(def ^:const TOKENS-PORT 18141)
(def ^:const ROUTER-PORT 18142)

(deftest two-requests-one-connection
  (future (http/http-listen PORT (fn [req] {:status 200 :body (str "path=" (:uri req))})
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
                            (fn [req] (if (= "/a" (:uri req))
                                        {:status 200 :headers "oops"}        ; render THROWS
                                        {:status 200 :body (str "served " (:uri req))}))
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

(deftest head-and-bodyless-responses-keep-framing
  ;; H.9: a HEAD response, a 204 whose handler set a body, a HEAD of a
  ;; streaming response, then a GET, all pipelined on one connection. A body on
  ;; any of the first three would be read as the start of the next response.
  (future (http/http-listen HEAD-PORT
                            (fn [req]
                              (case (:uri req)
                                "/empty" {:status 204 :body "stray"}
                                "/s"     {:status 200 :stream (fn [write!] (write! "streamed"))}
                                {:status 200 :body (str "body of " (:uri req))}))
                            {:idle-ms 5000}))
  (Thread/sleep 400)
  (let [fd (client/connect "127.0.0.1" HEAD-PORT)]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "HEAD /h HTTP/1.1\r\nHost: x\r\n\r\n"
                          "GET /empty HTTP/1.1\r\nHost: x\r\n\r\n"
                          "HEAD /s HTTP/1.1\r\nHost: x\r\n\r\n"
                          "GET /g HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (not (str/includes? resp "body of /h")))
      (is (str/includes? resp "content-length: 10\r\n"))  ; HEAD keeps GET's length
      (is (not (str/includes? resp "stray")))
      (is (str/includes? resp "HTTP/1.1 204 No Content\r\n"))
      (is (str/ends-with? resp "\r\n\r\nbody of /g"))
      (is (not (str/includes? resp "streamed")))            ; HEAD never runs the stream
      (is (not (str/includes? resp "\r\n0\r\n\r\n")))     ; nor writes its terminator
      (is (= 4 (count (re-seq #"HTTP/1\.1 " resp)))))))

(deftest connection-header-is-a-token-list
  ;; H.10: "close, TE" must close, so the pipelined /b is never served; an
  ;; HTTP/1.0 "Keep-Alive, foo" must keep, so its /d is.
  (future (http/http-listen TOKENS-PORT (fn [req] {:status 200 :body (str "served " (:uri req))})
                            {:idle-ms 5000}))
  (Thread/sleep 400)
  (let [fd (client/connect "127.0.0.1" TOKENS-PORT)]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "GET /a HTTP/1.1\r\nHost: x\r\nConnection: close, TE\r\n\r\n"
                          "GET /b HTTP/1.1\r\nHost: x\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/includes? resp "served /a"))
      (is (not (str/includes? resp "served /b")))))
  (let [fd (client/connect "127.0.0.1" TOKENS-PORT)]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "GET /c HTTP/1.0\r\nConnection: Keep-Alive, foo\r\n\r\n"
                          "GET /d HTTP/1.0\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/includes? resp "served /c"))
      (is (str/includes? resp "served /d")))))

(deftest head-through-the-router
  ;; A HEAD to a GET route used to be the router's 404. Now it falls back to
  ;; the GET handler and core drops the body, keeping GET's Content-Length;
  ;; a 405, an automatic OPTIONS 204 and a GET follow on the same connection
  ;; to prove the framing held.
  (future (http/http-listen ROUTER-PORT
                            (r/router [(r/GET "/r" (fn [_] {:status 200 :body "routed body"}))])
                            {:idle-ms 5000}))
  (Thread/sleep 400)
  (let [fd (client/connect "127.0.0.1" ROUTER-PORT)]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "HEAD /r HTTP/1.1\r\nHost: x\r\n\r\n"
                          "DELETE /r HTTP/1.1\r\nHost: x\r\n\r\n"
                          "OPTIONS /r HTTP/1.1\r\nHost: x\r\n\r\n"
                          "GET /r HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/starts-with? resp "HTTP/1.1 200 OK\r\n"))
      (is (str/includes? resp "content-length: 11\r\n"))
      (is (str/includes? resp "HTTP/1.1 405 Method Not Allowed\r\n"))
      (is (= 2 (count (re-seq #"allow: GET, HEAD, OPTIONS\r\n" resp))))  ; the 405 and the 204
      (is (str/includes? resp "HTTP/1.1 204 No Content\r\n"))
      (let [i (str/index-of resp "204 No Content")]          ; the 204's header block
        (is (not (str/includes? (subs resp i (str/index-of resp "\r\n\r\n" i)) "content-length"))))
      (is (= 1 (count (re-seq #"routed body" resp))))       ; only the GET carries it
      (is (str/ends-with? resp "\r\n\r\nrouted body"))
      (is (= 4 (count (re-seq #"HTTP/1\.1 " resp)))))))

;; :max-requests caps the requests one connection serves; the response that
;; reaches it closes. The default is 1000 (nginx's keepalive_requests): 100
;; closed one connection in a hundred under a keep-alive load.
(defn- pipelined-responses [opts n]
  (let [srv (http/run-server (fn [_] {:status 200 :body "ok"}) (merge {:port 0} opts))
        fd  (client/connect "127.0.0.1" (:port srv))]
    (try
      (client/set-recv-timeout! fd 5000)
      (client/send! fd (apply str (repeat n "GET / HTTP/1.1\r\nHost: x\r\n\r\n")))
      (count (re-seq #"HTTP/1\.1 200" (client/recv-all fd)))
      (finally (client/close fd) (http/stop-server srv)))))

(deftest max-requests-closes-at-the-cap
  (is (= 3 (pipelined-responses {:max-requests 3} 10))))

(deftest default-max-requests-is-1000
  (is (= 1000 http/MAX-REQUESTS))
  (is (= 150 (pipelined-responses {} 150)))
  ;; the 1000th response closes; the one after it never gets a reply
  (is (= 1000 (pipelined-responses {} 1001))))

;; ALWAYS exit (the server future never returns) — 0 on success, 1 on failure.
(let [{:keys [fail error]} (run-tests 'plumeria.keepalive-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
