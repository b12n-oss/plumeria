(ns plumeria.stream-test
  "F.2 gate: a handler that writes its response body incrementally via
  :stream, chunk-encoded on the wire."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.test-client :as client]
            [clojure.string :as str]))

(def ^:const PORT 18101)

(deftest streams-a-response-in-chunks
  (future (http/http-listen PORT
                            (fn [_req]
                              {:status 200
                               :stream (fn [write!] (write! "a") (write! "b") (write! "c"))})
                            {:idle-ms 5000}))
  (Thread/sleep 400)                                   ; let it bind
  (let [fd (client/connect "127.0.0.1" PORT)]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd "GET /a HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/includes? resp "HTTP/1.1 200 OK\r\n"))
      (is (str/includes? resp "transfer-encoding: chunked\r\n"))
      (is (str/includes? resp "connection: close\r\n"))
      (is (not (str/includes? resp "content-length")))
      (is (str/ends-with? resp "\r\n\r\n1\r\na\r\n1\r\nb\r\n1\r\nc\r\n0\r\n\r\n")))))

(deftest keep-alive-survives-a-stream
  (future (http/http-listen (+ PORT 1)
                            (fn [req] (if (= "/a" (:path req))
                                        {:status 200 :stream (fn [write!] (write! "x"))}
                                        {:status 200 :body (str "served " (:path req))}))
                            {:idle-ms 5000}))
  (Thread/sleep 400)
  (let [fd (client/connect "127.0.0.1" (+ PORT 1))]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "GET /a HTTP/1.1\r\nHost: x\r\n\r\n"
                          "GET /b HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/includes? resp "1\r\nx\r\n0\r\n\r\n"))     ; the streamed /a body
      (is (str/includes? resp "served /b")))))            ; the pipelined /b was served too

(deftest mid-stream-throw-closes-without-terminator-and-without-keep-alive
  (future (http/http-listen (+ PORT 2)
                            (fn [req] (if (= "/a" (:path req))
                                        {:status 200
                                         :stream (fn [write!] (write! "x") (throw (ex-info "boom" {})))}
                                        {:status 200 :body (str "served " (:path req))}))
                            {:idle-ms 5000}))
  (Thread/sleep 400)
  (let [fd (client/connect "127.0.0.1" (+ PORT 2))]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "GET /a HTTP/1.1\r\nHost: x\r\n\r\n"
                          "GET /b HTTP/1.1\r\nHost: x\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/ends-with? resp "1\r\nx\r\n"))              ; truncated right after the one good chunk
      (is (not (str/includes? resp "0\r\n\r\n")))          ; no terminator was written
      (is (not (str/includes? resp "served /b"))))))       ; pipelined /b was never served

(deftest empty-write-produces-no-wire-bytes
  (future (http/http-listen (+ PORT 3)
                            (fn [_req]
                              {:status 200
                               :stream (fn [write!] (write! "a") (write! "") (write! nil) (write! "b"))})
                            {:idle-ms 5000}))
  (Thread/sleep 400)
  (let [fd (client/connect "127.0.0.1" (+ PORT 3))]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd "GET /a HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
    (let [resp (client/recv-all fd)]
      (client/close fd)
      ;; empty writes are true no-ops: exactly a/b chunks + the real terminator,
      ;; no stray 0-length chunk in between.
      (is (str/ends-with? resp "\r\n\r\n1\r\na\r\n1\r\nb\r\n0\r\n\r\n")))))

(deftest render-head-failure-does-not-keep-alive
  ;; When a :stream handler's response can't render its head (non-map :headers
  ;; -> render-head THROWS), write-stream! must send a 500/Connection: close
  ;; fallback AND report sent-ok=false. Even though the request was HTTP/1.1
  ;; keep-alive (no explicit Connection header), the loop must NOT serve the
  ;; pipelined /b — the wire said close (regression guard for the
  ;; render-head-failure/sent-ok desync).
  (future (http/http-listen (+ PORT 10)
                            (fn [req]
                              (if (= "/a" (:path req))
                                {:status 200 :headers "oops"     ; render-head THROWS
                                 :stream (fn [write!] (write! "x"))}
                                {:status 200 :body (str "served " (:path req))}))
                            {:idle-ms 5000}))
  (Thread/sleep 400)
  (let [fd (client/connect "127.0.0.1" (+ PORT 10))]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "GET /a HTTP/1.1\r\nHost: x\r\n\r\n"
                          "GET /b HTTP/1.1\r\nHost: x\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/includes? resp "500"))                  ; got the 500 fallback
      (is (not (str/includes? resp "served /b"))))))   ; /b NOT served -> connection closed

(let [{:keys [fail error]} (run-tests 'plumeria.stream-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
