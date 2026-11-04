(ns plumeria.lifecycle-test
  "H.12/H.13/H.14 gate: the write timeout, the connection cap, the stop fn's
  graceful drain, and the accept loop outliving a failed accept, each against
  a real http-listen on its own port."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.socket :as socket]
            [plumeria.test-client :as client]
            [clojure.string :as str])
  (:import (java.net Socket)
           (java.util Arrays)))

(def ^:const PORT 18130)
;; A stalled reader takes in about 540 KB before the server's write parks
;; (measured on macOS loopback, 2026-10-08), so 4 MB leaves a wide margin.
(def ^:const BIG (* 4 1024 1024))

(defn- count-bytes
  "Read until EOF, a reset or a read timeout; answers the byte count."
  [^Socket s]
  (let [buf (byte-array 65536) in (.getInputStream s)]
    (loop [total 0]
      (let [n (try (.read in buf) (catch Exception _ -1))]
        (if (pos? n) (recur (+ total n)) total)))))

(defn- now [] (System/currentTimeMillis))

(defn- get-once
  "GET `path` on `c` (keep-alive) and answer the first read of the response."
  [c path]
  (client/send! c (str "GET " path " HTTP/1.1\r\nHost: x\r\n\r\n"))
  (client/recv c))

(defn- fresh-get
  "A one-shot GET on a new connection; answers the whole response."
  [port]
  (let [d (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! d 2000)
    (client/send! d "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
    (let [resp (client/recv-all d)] (client/close d) resp)))

(deftest stalled-reader-is-cut-off
  ;; H.12: the client asks for a large body and then doesn't read. Once the
  ;; kernel buffers fill, the server's write parks; :write-ms bounds that, so
  ;; the client finds fewer bytes than the full body when it finally reads.
  (let [b     (byte-array BIG)
        _     (Arrays/fill b (byte 120))
        body  (String. b "UTF-8")
        stop! (http/http-listen PORT (fn [_] {:status 200 :body body}) {:write-ms 300})
        c     (client/connect "127.0.0.1" PORT)]
    (client/send! c "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
    (Thread/sleep 1500)                                ; well past :write-ms
    (client/set-recv-timeout! c 3000)
    (let [n (count-bytes c)]
      (client/close c)
      (stop!)
      (is (pos? n))
      (is (< n BIG)))))

(deftest a-slow-reader-that-keeps-reading-is-not-cut-off
  ;; H.12: :write-ms bounds a write that makes no progress, not a long one. A
  ;; client that pauses 40 ms after every read drains each 64 KB slice well
  ;; inside :write-ms, yet takes seconds over 2 MB, far past it, and still gets
  ;; all of it.
  (let [port  (+ PORT 4)
        size  (* 2 1024 1024)
        b     (byte-array size)
        _     (Arrays/fill b (byte 120))
        body  (String. b "UTF-8")
        stop! (http/http-listen port (fn [_] {:status 200 :body body}) {:write-ms 500})
        c     (client/connect "127.0.0.1" port)
        t0    (now)]
    (client/send! c "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
    (client/set-recv-timeout! c 3000)
    (let [buf (byte-array 65536) in (.getInputStream ^Socket c)
          n   (loop [total 0]
                (let [k (try (.read in buf) (catch Exception _ -1))]
                  (if (pos? k)
                    (do (Thread/sleep 40) (recur (+ total k)))
                    total)))]
      (client/close c)
      (stop!)
      (is (> n size))                                  ; the whole body plus the head
      (is (> (- (now) t0) 1000)))))                    ; and it ran well past :write-ms

(deftest connection-cap-answers-503
  ;; H.13: with :max-connections 2 and two connections open, a third gets 503
  ;; and is closed; once one of the two closes, a new one is served again.
  (let [port  (+ PORT 1)
        stop! (http/http-listen port (fn [_] {:status 200 :body "ok"})
                                {:max-connections 2 :idle-ms 5000})
        a     (client/connect "127.0.0.1" port)
        b     (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! a 2000)
    (client/set-recv-timeout! b 2000)
    ;; a response on each proves both are registered, with no sleep to guess
    (is (str/includes? (get-once a "/") "ok"))
    (is (str/includes? (get-once b "/") "ok"))
    (let [c (client/connect "127.0.0.1" port)]
      (client/set-recv-timeout! c 2000)
      (let [resp (client/recv-all c)]
        (client/close c)
        (is (str/starts-with? resp "HTTP/1.1 503 Service Unavailable\r\n"))
        (is (str/includes? resp "connection: close\r\n"))))
    (client/close a)
    ;; a's slot frees once its fiber notices the close; poll rather than guess
    (let [deadline (+ (now) 3000)
          resp     (loop []
                     (let [r (fresh-get port)]
                       (if (or (str/starts-with? r "HTTP/1.1 200") (> (now) deadline))
                         r
                         (do (Thread/sleep 50) (recur)))))]
      (is (str/starts-with? resp "HTTP/1.1 200 OK\r\n")))
    (client/close b)
    (stop!)))

(deftest stop-drains-in-flight-and-closes-idle
  ;; H.13: stop! closes an idle keep-alive connection at once, lets an
  ;; in-flight request finish (with Connection: close), refuses new
  ;; connections, and answers true once every connection is gone.
  (let [port    (+ PORT 2)
        entered (promise)
        stop!   (http/http-listen port
                                  (fn [req]
                                    (when (= "/slow" (:uri req))
                                      (deliver entered true)
                                      (Thread/sleep 600))
                                    {:status 200 :body (str "done " (:uri req))})
                                  {:idle-ms 10000})
        idle  (client/connect "127.0.0.1" port)
        busy  (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! idle 3000)
    (client/set-recv-timeout! busy 3000)
    (client/send! idle "GET /first HTTP/1.1\r\nHost: x\r\n\r\n")
    (is (str/includes? (client/recv idle) "done /first"))   ; now idle, kept alive
    (client/send! busy "GET /slow HTTP/1.1\r\nHost: x\r\n\r\n")
    (is (true? (deref entered 3000 false)))                 ; /slow is in the handler
    (let [t0      (now)
          drained (future (stop! 5000))
          rest    (client/recv-all idle)
          idle-ms (- (now) t0)
          resp    (client/recv-all busy)]
      (client/close idle)
      (client/close busy)
      (is (= "" rest))
      (is (< idle-ms 1000))
      (is (str/includes? resp "done /slow"))
      (is (str/includes? resp "connection: close\r\n"))
      (is (true? @drained))
      (is (thrown? Exception (client/connect "127.0.0.1" port))))))

(deftest stop-gives-up-after-the-drain-timeout
  ;; H.13: a handler that outlives the drain timeout gets its connection
  ;; closed, and stop! answers false instead of waiting for it.
  (let [port    (+ PORT 3)
        entered (promise)
        stop!   (http/http-listen port
                                  (fn [_] (deliver entered true) (Thread/sleep 3000)
                                    {:status 200 :body "late"})
                                  {:idle-ms 10000})
        c       (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! c 5000)
    (client/send! c "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
    (is (true? (deref entered 3000 false)))
    (let [t0      (now)
          drained (stop! 300)
          resp    (client/recv-all c)
          ms      (- (now) t0)]
      (client/close c)
      (is (false? drained))
      (is (not (str/includes? resp "late")))
      (is (< ms 1500)))))

(deftest accept-loop-survives-failed-accepts
  ;; H.14: accept! answering :failed (EMFILE and the like) used to end the
  ;; accept loop, so the server never took another connection. Three failures
  ;; first, then the real accept: the request must still be served, and stop!
  ;; must still end the loop and drain.
  ;; A :failed must not be mistaken for a client either: closing one would
  ;; mean the loop had registered and served it as a connection.
  (let [port       (+ PORT 5)
        real       socket/accept!
        real-close socket/close!
        fails      (atom 3)
        bogus      (atom 0)]
    (with-redefs [socket/accept! (fn [ss]
                                   (if (pos? (swap! fails dec))
                                     :failed
                                     (real ss)))
                  socket/close!  (fn [s]
                                   (when (keyword? s) (swap! bogus inc))
                                   (real-close s))]
      (let [stop! (http/http-listen port (fn [_] {:status 200 :body "still here"}))]
        (Thread/sleep 400)
        (let [resp (fresh-get port)]
          (is (str/includes? resp "still here"))
          (is (<= @fails 0))
          (is (zero? @bogus))
          (is (true? (stop! 1000))))))))

(def ^:const HOST-PORT 18143)

;; :host picks the interface to bind; by default only loopback, so a server is
;; never reachable from the network unless asked to be
(deftest host-defaults-to-loopback
  (let [bound (atom [])
        real  socket/listen!]
    (with-redefs [socket/listen! (fn [host port] (swap! bound conj host) (real host port))]
      (let [stop (http/http-listen HOST-PORT (fn [_] {:status 200 :body "ok"}))]
        (stop))
      (let [stop (http/http-listen HOST-PORT (fn [_] {:status 200 :body "ok"}) {:host "0.0.0.0"})]
        (stop)))
    (is (= ["127.0.0.1" "0.0.0.0"] @bound)))
  (let [stop (http/http-listen HOST-PORT (fn [_] {:status 200 :body "ok"}))
        c    (client/connect "127.0.0.1" HOST-PORT)]
    (client/set-recv-timeout! c 2000)
    (client/send! c "GET / HTTP/1.1\r\nConnection: close\r\n\r\n")
    (is (str/starts-with? (client/recv-all c) "HTTP/1.1 200"))
    (client/close c)
    (stop)))

(deftest run-server-on-port-0-reports-its-port
  (let [h (http/run-server (fn [_] {:status 200 :body "hi"}) {:port 0})]
    (is (pos? (:port h)))
    (is (= "127.0.0.1" (:host h)))
    (is (fn? (:stop h)))
    (is (str/includes? (fresh-get (:port h)) "hi"))
    (is (true? (http/stop-server h)))))

(deftest run-server-defaults-and-stop-server-twice-is-true-both-times
  ;; default port 3000 is not bound here (it may be taken on a dev box);
  ;; the option map alone is checked through :port 0 plus a drain-ms arg
  (let [h (http/run-server (fn [_] {:status 204}) {:port 0})]
    (is (true? (http/stop-server h 500)))
    (is (true? (http/stop-server h 500)) "a second stop is a no-op that answers true")))

(deftest run-server-on-a-taken-port-throws
  (let [h (http/run-server (fn [_] {:status 204}) {:port 0})]
    (try
      (is (thrown? Exception (http/run-server (fn [_] {:status 204}) {:port (:port h)})))
      (finally (http/stop-server h)))))

(deftest http-listen-still-answers-a-stop-fn
  (let [stop! (http/http-listen 0 (fn [_] {:status 204}))]
    (is (fn? stop!))
    (is (true? (stop!)))))

;; ALWAYS exit: the servers' accept-loop fibers would otherwise keep the
;; process alive. 0 on success, 1 on failure.
(let [{:keys [fail error]} (run-tests 'plumeria.lifecycle-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
