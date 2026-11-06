(ns plumeria.socket-test
  "The socket layer under the HTTP server: an echo round trip on fibers with
  several clients at once, a timed-out read answering :eof on time, :eof when
  the peer closes, accept! once the server socket is closed (nil) or on any
  other failure (:failed), and write! on a closed socket."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.socket :as socket]
            [plumeria.test-client :as client]
            [jolt.fibers :as fib]
            [jolt.profile :as prof])
  (:import (java.net ServerSocket)))

(defn- echo-server
  "A server socket whose accept loop runs on a fiber, echoing one read per
  connection from that connection's own fiber."
  []
  (let [ss (socket/listen! "127.0.0.1" 0)]
    (fib/spawn
     (fn []
       (loop []
         (when-let [c (socket/accept! ss)]           ; nil once closed; :failed doesn't happen here
           (fib/spawn (fn []
                        (let [r (socket/read! c 2000)]
                          (when (bytes? r) (socket/write! c r))
                          (socket/close! c))))
           (recur)))))
    ss))

(deftest echo-round-trips-concurrently
  (let [ss   (echo-server)
        port (.getLocalPort ss)
        ok   (->> (range 20)
                  (mapv (fn [i]
                          (future
                            (let [c (client/connect "127.0.0.1" port)]
                              (client/set-recv-timeout! c 2000)
                              (client/send! c (str "ping-" i))
                              (let [r (client/recv-all c)]
                                (client/close c)
                                (= r (str "ping-" i)))))))
                  (map deref))]
    (is (= 20 (count (filter true? ok))))
    (socket/close! ss)))

(deftest bound-port-reports-the-kernel-chosen-port
  (let [ss (socket/listen! "127.0.0.1" 0)]
    (is (pos? (socket/bound-port ss)))
    (is (= (.getLocalPort ss) (socket/bound-port ss)))
    (socket/close! ss)))

(deftest read-into-a-reused-buffer-answers-fresh-arrays
  ;; P.3: a connection reads through one buffer of its own; each read! still
  ;; answers a new array holding exactly what arrived, never the buffer itself,
  ;; so a reader that keeps an earlier chunk doesn't see it overwritten
  (let [ss      (socket/listen! "127.0.0.1" 0)
        c       (client/connect "127.0.0.1" (.getLocalPort ss))
        srv     (socket/accept! ss)
        buf     (byte-array 65536)
        payload (byte-array (map #(unchecked-byte (mod % 251)) (range 200000)))]
    (doto (.getOutputStream c) (.write payload) (.flush))
    (client/close c)
    (let [chunks (loop [acc []]
                   (let [r (socket/read! srv 2000 buf)]
                     (if (bytes? r) (recur (conj acc r)) acc)))
          got    (into [] cat chunks)]
      (is (every? #(not (identical? buf %)) chunks))
      (is (= (count payload) (count got)))
      (is (= (vec payload) got) "earlier chunks were not overwritten by later reads"))
    (socket/close! srv)
    (socket/close! ss)))

(deftest a-small-read-allocates-for-what-arrived
  ;; P.3: jolt's InputStream.read(b off len) allocates `len` bytes of native
  ;; memory per call, so asking for the whole 64 KB buffer cost 64 KB of heap
  ;; and ~8 us on every request. read! asks for what is there (at least 4 KB)
  (let [ss  (socket/listen! "127.0.0.1" 0)
        c   (client/connect "127.0.0.1" (.getLocalPort ss))
        srv (socket/accept! ss)
        buf (byte-array 65536)
        msg (byte-array 120)
        out (.getOutputStream c)
        one (fn [] (.write out msg) (.flush out) (socket/read! srv 1000 buf))]
    (dotimes [_ 200] (one))                               ; warm
    (let [m (prof/measure (dotimes [_ 200] (one)))]
      ;; the measure includes the client's write and jolt's per-call recv work
      ;; (~6 KB for even a 128-byte read); a whole-buffer read is ~72 KB
      (is (< (/ (:allocated-bytes m) 200) 32768)
          (str "bytes allocated per 120-byte read: " (quot (:allocated-bytes m) 200))))
    (client/close c)
    (socket/close! srv)
    (socket/close! ss)))

(deftest read-returns-exactly-the-bytes-sent
  ;; more than one READ-CHUNK: every read! answers a byte array holding exactly
  ;; what arrived, so the concatenation equals the payload
  (let [ss      (socket/listen! "127.0.0.1" 0)
        c       (client/connect "127.0.0.1" (.getLocalPort ss))
        srv     (socket/accept! ss)
        payload (byte-array (map #(unchecked-byte (mod % 251)) (range 200000)))]
    (doto (.getOutputStream c) (.write payload) (.flush))
    (client/close c)
    (let [got (loop [acc []]
                (let [r (socket/read! srv 2000)]
                  (if (bytes? r) (recur (into acc r)) acc)))]
      (is (= (count payload) (count got)))
      (is (= (vec payload) got)))
    (socket/close! srv) (socket/close! ss)))

(deftest read-times-out-to-eof
  (let [ss   (socket/listen! "127.0.0.1" 0)
        c    (client/connect "127.0.0.1" (.getLocalPort ss))
        srv  (socket/accept! ss)
        t0   (System/currentTimeMillis)
        r    (socket/read! srv 300)
        took (- (System/currentTimeMillis) t0)]
    (is (= :eof r))
    (is (<= 250 took 1500) (str "timed out after " took " ms"))
    (client/close c) (socket/close! srv) (socket/close! ss)))

(deftest plain-socket-transport-is-unchanged
  (let [ss  (socket/listen! "127.0.0.1" 0)
        c   (client/connect "127.0.0.1" (.getLocalPort ss))
        srv (socket/accept! ss)]
    (is (nil? (socket/release! srv)))
    (is (nil? (socket/goodbye srv)))
    (is (= "127.0.0.1" (socket/remote-addr srv)))
    (client/close c) (socket/close! srv) (socket/close! ss)))

(deftest peer-close-reads-eof
  (let [ss  (socket/listen! "127.0.0.1" 0)
        c   (client/connect "127.0.0.1" (.getLocalPort ss))
        srv (socket/accept! ss)]
    (client/close c)
    (is (= :eof (socket/read! srv 2000)))
    (socket/close! srv) (socket/close! ss)))

(deftest a-failed-accept-on-an-open-listener-is-failed
  ;; H.14: an unbound ServerSocket's accept throws while the socket is still
  ;; open, which stands in for EMFILE (jolt keeps the errno to itself).
  (let [ss (ServerSocket.)]
    (is (= :failed (socket/accept! ss)))
    (socket/close! ss)
    (is (nil? (socket/accept! ss)))))

(deftest accept-after-close-is-nil
  (let [ss (socket/listen! "127.0.0.1" 0)]
    (socket/close! ss)
    (is (nil? (socket/accept! ss)))))

(deftest write-to-closed-socket-is-false
  (let [ss  (socket/listen! "127.0.0.1" 0)
        c   (client/connect "127.0.0.1" (.getLocalPort ss))
        srv (socket/accept! ss)]
    (socket/close! srv)
    (is (false? (socket/write! srv (.getBytes "x" "UTF-8"))))
    (client/close c) (socket/close! ss)))

(let [{:keys [fail error]} (run-tests 'plumeria.socket-test)]
  (shutdown-agents)
  (System/exit (if (pos? (+ fail error)) 1 0)))
