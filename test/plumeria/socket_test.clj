(ns plumeria.socket-test
  "The socket layer under the HTTP server: an echo round trip on fibers with
  several clients at once, a timed-out read answering :eof on time, :eof when
  the peer closes, accept! once the server socket is closed (nil) or on any
  other failure (:failed), and write! on a closed socket."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.socket :as socket]
            [plumeria.test-client :as client]
            [jolt.fibers :as fib])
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
