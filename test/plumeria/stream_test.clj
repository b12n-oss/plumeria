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

;; ---- F.2b: HTTP/1.0 gets a close-delimited stream ---------------------------
(defn- http10-server [port]
  (future (http/http-listen port
                            (fn [req]
                              (case (:path req)
                                "/s"     {:status 200
                                          :stream (fn [write!] (write! "a") (write! "") (write! "b") (write! "c"))}
                                "/empty" {:status 204 :stream (fn [write!] (write! "never"))}
                                "/boom"  {:status 200
                                          :stream (fn [write!] (write! "x") (throw (ex-info "boom" {})))}
                                {:status 200 :body (str "served " (:path req))}))
                            {:idle-ms 5000}))
  (Thread/sleep 400))

(deftest http10-stream-is-close-delimited
  ;; A 1.0 client asking for keep-alive still gets Connection: close, no chunk
  ;; framing, and the raw bytes; the pipelined /b is never served.
  (http10-server (+ PORT 11))
  (let [fd (client/connect "127.0.0.1" (+ PORT 11))]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "GET /s HTTP/1.0\r\nConnection: keep-alive\r\n\r\n"
                          "GET /b HTTP/1.0\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/starts-with? resp "HTTP/1.1 200 OK\r\n"))
      (is (str/includes? resp "connection: close\r\n"))
      (is (not (str/includes? resp "transfer-encoding")))
      (is (not (str/includes? resp "content-length")))
      (is (str/ends-with? resp "\r\n\r\nabc"))
      (is (not (str/includes? resp "served /b"))))))

(deftest http10-buffered-body-still-keeps-alive
  ;; Only streams lose 1.0 keep-alive: a :body response has a Content-Length.
  (http10-server (+ PORT 12))
  (let [fd (client/connect "127.0.0.1" (+ PORT 12))]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "GET /a HTTP/1.0\r\nConnection: keep-alive\r\n\r\n"
                          "GET /b HTTP/1.0\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/includes? resp "served /a"))
      (is (str/includes? resp "served /b")))))

(deftest http10-headers-only-streams-close-too
  ;; HEAD of a stream and a bodyless-status stream write headers only, and
  ;; still close for a 1.0 client: the pipelined /b after each is never served.
  (http10-server (+ PORT 13))
  (doseq [first-req ["HEAD /s HTTP/1.0\r\nConnection: keep-alive\r\n\r\n"
                     "GET /empty HTTP/1.0\r\nConnection: keep-alive\r\n\r\n"]]
    (let [fd (client/connect "127.0.0.1" (+ PORT 13))]
      (client/set-recv-timeout! fd 2000)
      (client/send! fd (str first-req "GET /b HTTP/1.0\r\n\r\n"))
      (let [resp (client/recv-all fd)]
        (client/close fd)
        (is (str/includes? resp "connection: close\r\n"))
        (is (not (str/includes? resp "transfer-encoding")))
        (is (not (str/includes? resp "never")))
        (is (str/ends-with? resp "\r\n\r\n"))
        (is (not (str/includes? resp "served /b")))))))

(deftest http10-mid-stream-throw-just-closes
  ;; The bytes written before the throw go out, then the close; a 1.0 client
  ;; can't tell this from a complete body (documented limit of F.2b).
  (http10-server (+ PORT 14))
  (let [fd (client/connect "127.0.0.1" (+ PORT 14))]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd (str "GET /boom HTTP/1.0\r\nConnection: keep-alive\r\n\r\n"
                          "GET /b HTTP/1.0\r\n\r\n"))
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (is (str/ends-with? resp "\r\n\r\nx"))
      (is (not (str/includes? resp "served /b"))))))

(let [{:keys [fail error]} (run-tests 'plumeria.stream-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
