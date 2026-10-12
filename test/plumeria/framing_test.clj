(ns plumeria.framing-test
  "H.1 gate: the request-framing rejections (400/413/431/501) asserted at the
  wire level, plus a valid 200. Real http-listen on a background future; each
  case is a fresh raw request via plumeria.test-client."
  (:require [clojure.test :refer [deftest is run-tests testing]]
            [plumeria.core :as http]
            [plumeria.test-client :as client]
            [clojure.string :as str]))

(def ^:const PORT 18100)

(defn- status
  "Send `raw` on a fresh connection; return the response status line."
  [raw]
  (let [fd (client/connect "127.0.0.1" PORT)]
    (client/set-recv-timeout! fd 2000)
    (client/send! fd raw)
    (let [resp (client/recv-all fd)]
      (client/close fd)
      (first (str/split resp #"\r\n")))))

(defn- timed-exchange
  "Send `raw` (or nothing, when nil) on a fresh connection and read until the
  server closes; returns [response elapsed-ms]."
  [raw]
  (let [c (client/connect "127.0.0.1" PORT)]
    (client/set-recv-timeout! c 2000)
    (when raw (client/send! c raw))
    (let [t0 (System/currentTimeMillis) resp (client/recv-all c)]
      (client/close c)
      [resp (- (System/currentTimeMillis) t0)])))

(deftest framing-wire-responses
  ;; tiny limits so the size-limit cases fire without huge payloads; a short
  ;; idle-ms (800, still > the fast cases) so the stalled-body case idle-closes
  ;; quickly (must be < the client's 2000ms recv timeout in `status`).
  (future (http/http-listen PORT (fn [_] {:status 200 :body "ok"})
                            {:idle-ms 600 :request-ms 900 :max-head 80 :max-body 8}))
  (Thread/sleep 400)
  (is (str/includes? (status "GET / HTTP/1.1\r\nContent-Length: abc\r\n\r\n") "400"))          ; malformed CL
  (is (str/includes? (status "GET / HTTP/1.1\r\nTransfer-Encoding: gzip, chunked\r\n\r\n") "501")) ; TE coding other than chunked
  (is (str/includes? (status "GET / HTTP/1.1\r\nTransfer-Encoding : chunked\r\n\r\n") "400")) ; WS-before-colon TE -> 400 (H.6)
  (is (str/includes? (status (str "GET / HTTP/1.1\r\nX" (char 11) "Y: v\r\n\r\n")) "400")) ; VT field-name -> 400 (H.7)
  (is (str/includes? (status "GET / HTTP/1.1\r\nX: a\nContent-Length: 5\r\n\r\n") "400")) ; internal bare LF -> 400 (H.7)
  (is (str/includes? (status "GET / HTTP/1.1\nHost: x\n\n") "400")) ; pure bare-LF terminator -> 400 (H.7)
  (is (str/includes? (status "GET / HTTP/1.1\r\nContent-Length: 5\r\nContent-Length: 6\r\n\r\n") "400")) ; dup CL
  (is (str/includes? (status "garbage\r\n\r\n") "400"))                                        ; bad request line
  (is (str/includes? (status "POST / HTTP/1.1\r\nContent-Length: 99\r\n\r\n") "413"))          ; body > max-body
  ;; an UNTERMINATED head that overflows max-head (no CRLFCRLF) -> 431
  (is (str/includes? (status (str "GET /" (apply str (repeat 90 "a")) " HTTP/1.1\r\n")) "431"))
  ;; H.16: a TERMINATED head over max-head, sent in one write -> 431 too
  (is (str/includes? (status (str "GET /" (apply str (repeat 90 "a")) " HTTP/1.1\r\n\r\n")) "431"))
  (is (str/includes? (status "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n") "200")) ; valid
  ;; H.8: wire versions of the parser rules
  (is (str/includes? (status "GET / HTTP/9.9\r\nHost: x\r\n\r\n") "505"))                 ; unsupported version
  (is (str/includes? (status "GET / HTTP/1.1\r\nbogus-line\r\n\r\n") "400"))              ; colon-less line
  (is (str/includes? (status "GET / HTTP/1.1\r\nX-A: 1\r\n folded\r\n\r\n") "400"))      ; obs-fold
  (is (str/includes? (status "GET  / HTTP/1.1\r\n\r\n") "400"))                           ; two spaces
  ;; stalled body (H.8: now 408): a complete head declaring 5 body bytes (<=
  ;; max-body 8, so read-body! PARKS rather than 413-ing), none sent. The request
  ;; has started, so when :request-ms (900) passes the server answers 408 and
  ;; closes, well under the 2000ms client recv-timeout.
  (let [[resp dt] (timed-exchange "POST / HTTP/1.1\r\nContent-Length: 5\r\n\r\n")]
    (is (str/includes? resp "408"))
    (is (< dt 1500)))
  ;; stalled head: part of a request line, then nothing -> 408 at ~request-ms
  (let [[resp dt] (timed-exchange "GET / HTTP/1.1\r\nHost: x\r\n")]
    (is (str/includes? resp "408"))
    (is (< 700 dt 1500) (str "408 after " dt " ms")))
  ;; silent client: connects, sends nothing -> closed with NO response once the
  ;; idle window (600) passes; no request was started, so no 408
  (let [[resp dt] (timed-exchange nil)]
    (is (= "" resp))
    (is (< dt 1200) (str "closed after " dt " ms")))
  ;; dripping client: one byte every 150ms, so it never goes idle; the request
  ;; deadline runs from the FIRST byte, so it still gets 408 at ~900ms rather
  ;; than holding the connection for as long as it keeps dripping
  (let [c    (client/connect "127.0.0.1" PORT)
        _    (client/set-recv-timeout! c 3000)
        drip (future (try (doseq [ch "GET / HTTP/1.1\r\nHost: example\r\n\r\n"]
                            (client/send! c (str ch))
                            (Thread/sleep 150))
                          (catch Exception _ nil)))
        t0   (System/currentTimeMillis)
        resp (client/recv-all c)
        dt   (- (System/currentTimeMillis) t0)]
    (client/close c)
    (is (str/includes? resp "408"))
    (is (< 700 dt 1700) (str "408 after " dt " ms"))))

;; Expect: 100-continue. A client that sends it waits for a 100 before the
;; body (curl gives up after 1 s and sends anyway), so the server answers the
;; head with an interim 100 when it will read the body, and not when it won't.
(def ^:const CONTINUE-PORT 18102)
(def ^:const CONTINUE "HTTP/1.1 100 Continue\r\n\r\n")

(defn- continue-exchange
  "Send `head` alone, read what arrives within 500 ms, then send `body` (when
  given) and read to close; answers [first-read rest]."
  [head body]
  (let [c (client/connect "127.0.0.1" CONTINUE-PORT)]
    (client/set-recv-timeout! c 500)
    (client/send! c head)
    (let [first-read (client/recv c)]
      (client/set-recv-timeout! c 2000)
      (when body (client/send! c body))
      (let [more (client/recv-all c)]
        (client/close c)
        [first-read more]))))

(deftest expect-100-continue
  (future (http/http-listen CONTINUE-PORT
                            (fn [req] {:status 200 :body (str "got " (count (slurp (:body req))))})
                            {:max-body 8}))
  (Thread/sleep 400)
  (let [[a b] (continue-exchange (str "POST / HTTP/1.1\r\nExpect: 100-continue\r\n"
                                      "Content-Length: 5\r\nConnection: close\r\n\r\n")
                                 "hello")]
    (is (= CONTINUE a) "a 100 arrives before the body is sent")
    (is (str/starts-with? b "HTTP/1.1 200") b)
    (is (str/ends-with? b "got 5") b))
  (testing "the expectation is case-insensitive"
    (let [[a _] (continue-exchange (str "POST / HTTP/1.1\r\nExpect: 100-Continue\r\n"
                                        "Content-Length: 5\r\nConnection: close\r\n\r\n")
                                   "hello")]
      (is (= CONTINUE a))))
  (testing "a body the server will refuse gets the 413 and no 100"
    (let [[a b] (continue-exchange (str "POST / HTTP/1.1\r\nExpect: 100-continue\r\n"
                                        "Content-Length: 99\r\n\r\n")
                                   nil)
          resp  (str a b)]
      (is (str/starts-with? resp "HTTP/1.1 413") resp)
      (is (not (str/includes? resp "100 Continue")) resp)))
  (testing "no 100 without a body, without the header, or to HTTP/1.0"
    (doseq [raw [(str "GET / HTTP/1.1\r\nExpect: 100-continue\r\nConnection: close\r\n\r\n")
                 (str "POST / HTTP/1.1\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello")
                 (str "POST / HTTP/1.0\r\nExpect: 100-continue\r\nContent-Length: 5\r\n\r\nhello")]]
      (let [[a b] (continue-exchange raw nil)
            resp  (str a b)]
        (is (not (str/includes? resp "100 Continue")) (pr-str raw))
        (is (str/includes? (first (str/split resp #"\r\n")) " 200 ") (pr-str raw))))))

;; ALWAYS exit (the server future never returns) — 0 on success, 1 on failure.
(let [{:keys [fail error]} (run-tests 'plumeria.framing-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
