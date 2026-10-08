(ns plumeria.lifecycle-test
  "H.12/H.13 gate: the write timeout, the connection cap and the stop fn's
  graceful drain, each against a real http-listen on its own port."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.test-client :as client]
            [clojure.string :as str])
  (:import (java.net Socket)
           (java.util Arrays)))

(def ^:const PORT 18130)
(def ^:const BIG (* 32 1024 1024))

(defn- count-bytes
  "Read until EOF, a reset or a read timeout; answers the byte count."
  [^Socket s]
  (let [buf (byte-array 65536) in (.getInputStream s)]
    (loop [total 0]
      (let [n (try (.read in buf) (catch Exception _ -1))]
        (if (pos? n) (recur (+ total n)) total)))))

(defn- now [] (System/currentTimeMillis))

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
    (Thread/sleep 200)
    (let [c (client/connect "127.0.0.1" port)]
      (client/set-recv-timeout! c 2000)
      (let [resp (client/recv-all c)]
        (client/close c)
        (is (str/starts-with? resp "HTTP/1.1 503 Service Unavailable\r\n"))
        (is (str/includes? resp "connection: close\r\n"))))
    (client/close a)
    (Thread/sleep 200)
    (let [d (client/connect "127.0.0.1" port)]
      (client/set-recv-timeout! d 2000)
      (client/send! d "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
      (let [resp (client/recv-all d)]
        (client/close d)
        (is (str/starts-with? resp "HTTP/1.1 200 OK\r\n"))))
    (client/close b)
    (stop!)))

(deftest stop-drains-in-flight-and-closes-idle
  ;; H.13: stop! closes an idle keep-alive connection at once, lets an
  ;; in-flight request finish (with Connection: close), refuses new
  ;; connections, and answers true once every connection is gone.
  (let [port  (+ PORT 2)
        stop! (http/http-listen port
                                (fn [req]
                                  (when (= "/slow" (:path req)) (Thread/sleep 600))
                                  {:status 200 :body (str "done " (:path req))})
                                {:idle-ms 10000})
        idle  (client/connect "127.0.0.1" port)
        busy  (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! idle 3000)
    (client/set-recv-timeout! busy 3000)
    (client/send! idle "GET /first HTTP/1.1\r\nHost: x\r\n\r\n")
    (is (str/includes? (client/recv idle) "done /first"))   ; now idle, kept alive
    (client/send! busy "GET /slow HTTP/1.1\r\nHost: x\r\n\r\n")
    (Thread/sleep 100)                                      ; /slow is in the handler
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
  (let [port  (+ PORT 3)
        stop! (http/http-listen port
                                (fn [_] (Thread/sleep 3000) {:status 200 :body "late"})
                                {:idle-ms 10000})
        c     (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! c 5000)
    (client/send! c "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
    (Thread/sleep 100)
    (let [t0      (now)
          drained (stop! 300)
          resp    (client/recv-all c)
          ms      (- (now) t0)]
      (client/close c)
      (is (false? drained))
      (is (not (str/includes? resp "late")))
      (is (< ms 1500)))))

;; ALWAYS exit: the servers' accept-loop fibers would otherwise keep the
;; process alive. 0 on success, 1 on failure.
(let [{:keys [fail error]} (run-tests 'plumeria.lifecycle-test)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
