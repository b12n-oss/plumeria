(ns plumeria.reject-test
  "Q.1 gate: every rejection plumeria writes, compared byte for byte with what
  response/render-bytes makes for it, so the status, the headers, the body
  text and whether it was rendered as a HEAD answer are all pinned. A
  rejection at the head stage (before the method is known) carries its body
  even for HEAD; one at the body stage of a HEAD request doesn't. Real
  run-server; raw requests via plumeria.test-client."
  (:require [clojure.test :refer [deftest is run-tests testing]]
            [plumeria.core :as http]
            [plumeria.response :as response]
            [plumeria.test-client :as client]))

(def ^:private server
  (http/run-server (fn [_] {:status 200 :body "ok"})
                   {:port 0 :idle-ms 600 :request-ms 900 :max-head 80 :max-body 8
                    :stream-body (fn [req] (case (:uri req)
                                             "/s" true
                                             "/boom" (throw (ex-info "pred" {}))
                                             false))
                    :max-stream-body 8
                    :on-error (fn [_] nil)}))

(defn- exchange
  "Send `raw` on a fresh connection and read until the server closes."
  [raw]
  (let [s (client/connect "127.0.0.1" (:port server))]
    (client/set-recv-timeout! s 2000)
    (client/send! s raw)
    (let [resp (client/recv-all s)]
      (client/close s)
      resp)))

(defn- expected [status body head?]
  (String. ^bytes (response/render-bytes {:status status :body body} "close" head?) "UTF-8"))

(defn- check [raw status body head?]
  (is (= (expected status body head?) (exchange raw)) (pr-str raw)))

(deftest head-stage-rejections-carry-a-body
  (testing "a stalled head, GET and HEAD alike: 408 with its body"
    (check "GET / HTTP/1.1\r\nHost: x" 408 "request timeout" false)
    (check "HEAD / HTTP/1.1\r\nHost: x" 408 "request timeout" false))
  (check "HEAD / HTTP/1.1\nHost: x\n\n" 400 "bad request" false)                     ; bad terminator
  (check (str "HEAD /" (apply str (repeat 90 "a")) " HTTP/1.1\r\n\r\n")
         431 "request header fields too large" false)
  (check "garbage\r\n\r\n" 400 "bad request" false)                                  ; unparsable
  (check "HEAD / HTTP/1.1\r\nContent-Length: abc\r\n\r\n" 400 "bad request" false)   ; framing reject
  (check "HEAD / HTTP/1.1\r\nTransfer-Encoding: gzip, chunked\r\n\r\n" 501 "not implemented" false)
  (check "HEAD / HTTP/9.9\r\nHost: x\r\n\r\n" 505 "http version not supported" false))

(deftest head-body-stage-rejections-have-no-body
  (check "HEAD / HTTP/1.1\r\nContent-Length: 99\r\n\r\n" 413 "payload too large" true)
  (check "HEAD / HTTP/1.1\r\nContent-Length: 5\r\n\r\n" 408 "request timeout" true)  ; stalled body
  (check "HEAD / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n" 400 "bad request" true)
  (check "HEAD /boom HTTP/1.1\r\nContent-Length: 3\r\n\r\nabc" 500 "error" true)      ; the predicate threw
  (check "HEAD /s HTTP/1.1\r\nContent-Length: 99\r\n\r\n" 413 "payload too large" true)) ; streamed, over the cap

(deftest get-body-stage-rejections-carry-a-body
  (check "GET / HTTP/1.1\r\nContent-Length: 99\r\n\r\n" 413 "payload too large" false)
  (check "GET / HTTP/1.1\r\nContent-Length: 5\r\n\r\n" 408 "request timeout" false)
  (check "GET / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n" 400 "bad request" false))

(def ^:private erroring
  (http/run-server (fn [_] (throw (Error. "not an Exception")))
                   {:port 0 :stream-body true :on-error (fn [_] nil)}))

(defn- wait-until [pred ms]
  (loop [left ms]
    (cond (pred) true
          (neg? left) false
          :else (do (Thread/sleep 20) (recur (- left 20))))))

(deftest a-throwing-step-still-closes-the-connection
  ;; an Error passes every `catch Exception` on the way, so only the
  ;; connection's finally stands between it and a leaked socket
  (let [s  (client/connect "127.0.0.1" (:port erroring))
        t0 (System/currentTimeMillis)]
    (client/set-recv-timeout! s 2000)
    (client/send! s "POST /s HTTP/1.1\r\nContent-Length: 3\r\n\r\nabc")
    (client/recv-all s)
    (is (< (- (System/currentTimeMillis) t0) 2000) "the server closed the connection")
    (client/close s)
    (is (wait-until #(zero? (:connections (http/server-stats erroring))) 1000)
        "the registry entry is gone")))

(let [{:keys [fail error]} (run-tests 'plumeria.reject-test)]
  (http/stop-server server 0)
  (http/stop-server erroring 0)
  (System/exit (if (pos? (+ fail error)) 1 0)))
